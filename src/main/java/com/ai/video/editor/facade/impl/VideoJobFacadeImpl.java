package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.RecordingInfo;
import com.ai.video.editor.dto.VideoJobMetadata;
import com.ai.video.editor.dto.VideoJobRequest;
import com.ai.video.editor.dto.VideoJobResponse;
import com.ai.video.editor.dto.VideoMetadata;
import com.ai.video.editor.enums.VideoJobStatus;
import com.ai.video.editor.facade.RecordingDiscoveryFacade;
import com.ai.video.editor.facade.VideoJobFacade;
import com.ai.video.editor.service.VideoInspectionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * Validates and persists video jobs in the configured jobs directory.
 *
 * <p>A job is staged in a temporary directory and moved to its final location
 * only after its request, chess response, and initial status have been written.
 */
@Service
@Slf4j
public class VideoJobFacadeImpl implements VideoJobFacade {
    private static final String REQUEST_FILE = "request.json";
    private static final String STATUS_FILE = "status.json";
    private static final String METADATA_FILE = "metadata.json";
    private static final String JOBS_LOCK_FILE = ".jobs.lock";

    private final ObjectMapper objectMapper;
    private final Path jobsDirectory;
    private final RecordingDiscoveryFacade recordingDiscoveryFacade;
    private final VideoInspectionService videoInspectionService;

    @Autowired
    public VideoJobFacadeImpl(
            ObjectMapper objectMapper,
            @Value("${video.jobs.directory:jobs}") String jobsDirectory,
            RecordingDiscoveryFacade recordingDiscoveryFacade,
            VideoInspectionService videoInspectionService) {
        this.objectMapper = objectMapper;
        this.jobsDirectory = Path.of(jobsDirectory).toAbsolutePath().normalize();
        this.recordingDiscoveryFacade = recordingDiscoveryFacade;
        this.videoInspectionService = videoInspectionService;
    }

    public VideoJobFacadeImpl(ObjectMapper objectMapper, String jobsDirectory) {
        this(objectMapper, jobsDirectory, null, null);
    }

    /**
     * Accepts a new job, reuses an existing job for an identical request, and rejects
     * an existing job ID when the submitted payload differs.
     *
     * @return the accepted job ID and its initial status
     * @throws ResponseStatusException if the request is invalid, conflicts with an existing
     *                                  job, or cannot be persisted
     */
    @Override
    public synchronized VideoJobResponse receiveVideoRequest(VideoJobRequest request) {
        if (request == null || request.getJobId() == null
                || !request.getJobId().matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A valid jobId is required");
        }
        if (request.getChessResponse() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A chess agent response is required");
        }

        String jobId = request.getJobId();
        Path jobDirectory = jobsDirectory.resolve(jobId).normalize();
        if (!jobDirectory.startsWith(jobsDirectory)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid jobId");
        }

        Path temporaryDirectory = null;
        try {
            Files.createDirectories(jobsDirectory);
            Path lockPath = jobsDirectory.resolve(JOBS_LOCK_FILE);
            try (FileChannel lockChannel = FileChannel.open(
                    lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = lockChannel.lock()) {
                if (Files.exists(jobDirectory)) {
                    return handleExistingJob(jobDirectory, request, jobId);
                }

                temporaryDirectory = Files.createTempDirectory(jobsDirectory, ".tmp-job-");
                objectMapper.writerWithDefaultPrettyPrinter()
                        .writeValue(temporaryDirectory.resolve(REQUEST_FILE).toFile(), request);
                writeStatus(temporaryDirectory, jobId, VideoJobStatus.WAITING_FOR_RECORDING);
                moveJobDirectory(temporaryDirectory, jobDirectory, jobId);
                temporaryDirectory = null;
            }
        } catch (FileAlreadyExistsException exception) {
            cleanupTemporaryDirectory(temporaryDirectory, jobId, exception);
            log.warn("Rejecting video job because jobId {} already exists", jobId);
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A job with this jobId already exists");
        } catch (ResponseStatusException exception) {
            cleanupTemporaryDirectory(temporaryDirectory, jobId, exception);
            throw exception;
        } catch (IOException exception) {
            cleanupTemporaryDirectory(temporaryDirectory, jobId, exception);
            log.error("Failed to persist video job {}", jobId, exception);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Could not save the video job", exception);
        }

        log.info("Accepted video job {}", jobId);
        return new VideoJobResponse(jobId, VideoJobStatus.WAITING_FOR_RECORDING, "Job accepted");
    }

    @Override
    public synchronized VideoJobResponse associateRecording(String jobId, String fileName) {
        if (jobId == null || !jobId.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A valid jobId is required");
        }
        if (!isFileName(fileName)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A recording filename is required");
        }

        Path jobDirectory;
        VideoJobStatus currentStatus;
        try {
            Path realJobsDirectory = jobsDirectory.toRealPath();
            Path requestedJobDirectory = jobsDirectory.resolve(jobId).normalize();
            if (!requestedJobDirectory.startsWith(jobsDirectory)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid jobId");
            }
            jobDirectory = requestedJobDirectory.toRealPath();
            if (!jobDirectory.startsWith(realJobsDirectory) || !Files.isDirectory(jobDirectory)) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Video job was not found");
            }
            currentStatus = readStatus(jobDirectory);
        } catch (ResponseStatusException exception) {
            throw exception;
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Video job was not found", exception);
        }

        if (currentStatus != VideoJobStatus.WAITING_FOR_RECORDING
                && currentStatus != VideoJobStatus.RECORDING_SELECTED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "A recording cannot be selected after video processing has started");
        }

        RecordingInfo selectedRecording = findRecording(fileName);
        VideoMetadata videoMetadata;
        try {
            videoMetadata = videoInspectionService.inspectVideo(fileName);
        } catch (IOException | IllegalArgumentException exception) {
            log.warn("Could not inspect recording {} for job {}", fileName, jobId, exception);
            throw new ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "The selected recording could not be inspected", exception);
        }

        RecordingInfo validatedRecording = findRecording(fileName);
        if (!sameRecording(selectedRecording, validatedRecording)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "The selected recording changed during inspection; please select it again");
        }

        try {
            objectMapper.writerWithDefaultPrettyPrinter()
                    .writeValue(jobDirectory.resolve(METADATA_FILE).toFile(),
                            new VideoJobMetadata(validatedRecording, videoMetadata));
            writeStatus(jobDirectory, jobId, VideoJobStatus.RECORDING_SELECTED);
        } catch (IOException exception) {
            log.error("Failed to save recording selection for video job {}", jobId, exception);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "Could not save the recording selection", exception);
        }

        return new VideoJobResponse(jobId, VideoJobStatus.RECORDING_SELECTED, "Recording selected");
    }

    private RecordingInfo findRecording(String fileName) {
        if (recordingDiscoveryFacade == null) {
            throw new ResponseStatusException(
                    HttpStatus.INTERNAL_SERVER_ERROR, "Recording discovery is not configured");
        }
        return recordingDiscoveryFacade.discoverRecordings().stream()
                .filter(recording -> fileName.equals(recording.getFileName()))
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "Recording was not found in the configured recordings directory"));
    }

    private boolean isFileName(String fileName) {
        return fileName != null && !fileName.isBlank()
                && !".".equals(fileName) && !"..".equals(fileName)
                && !fileName.contains("/") && !fileName.contains("\\")
                && fileName.indexOf('\0') < 0;
    }

    private boolean sameRecording(RecordingInfo first, RecordingInfo second) {
        return Objects.equals(first.getFilePath(), second.getFilePath())
                && first.getFileSize() == second.getFileSize()
                && first.getLastModified() == second.getLastModified();
    }

    /**
     * Reuses an existing job for an identical request; a changed payload conflicts.
     * The persisted status is returned so retries reflect the job's current state.
     */
    private VideoJobResponse handleExistingJob(
            Path jobDirectory, VideoJobRequest request, String jobId) throws IOException {
        Path requestFile = jobDirectory.resolve(REQUEST_FILE);
        if (!Files.isRegularFile(requestFile)) {
            log.warn("Rejecting duplicate jobId {} because its saved request is missing", jobId);
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A job with this jobId already exists");
        }

        VideoJobRequest savedRequest = objectMapper.readValue(requestFile.toFile(), VideoJobRequest.class);
        if (!savedRequest.equals(request)) {
            log.warn("Rejecting duplicate jobId {} because the payload differs", jobId);
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "A job with this jobId already exists with a different payload");
        }

        VideoJobStatus status = readStatus(jobDirectory);
        log.info("Returning existing job {} for an identical request with status {}", jobId, status);
        return new VideoJobResponse(jobId, status, "Job already accepted");
    }

    /** Reads and validates the status persisted for an existing job. */
    private VideoJobStatus readStatus(Path jobDirectory) throws IOException {
        Map<?, ?> statusDocument = objectMapper.readValue(
                jobDirectory.resolve(STATUS_FILE).toFile(), Map.class);
        Object statusValue = statusDocument.get("status");
        if (!(statusValue instanceof String statusName)) {
            throw new IOException("Saved job status is missing or invalid");
        }
        try {
            return VideoJobStatus.valueOf(statusName);
        } catch (IllegalArgumentException exception) {
            throw new IOException("Saved job status is not recognized", exception);
        }
    }

    /** Writes the job ID and its initial or updated status. */
    private void writeStatus(Path jobDirectory, String jobId, VideoJobStatus status) throws IOException {
        objectMapper.writerWithDefaultPrettyPrinter()
                .writeValue(jobDirectory.resolve(STATUS_FILE).toFile(),
                        Map.of("jobId", jobId, "status", status));
    }

    /**
     * Publishes the fully written staging directory; falls back when the filesystem
     * does not support atomic directory moves.
     */
    private void moveJobDirectory(Path temporaryDirectory, Path jobDirectory, String jobId) throws IOException {
        try {
            Files.move(temporaryDirectory, jobDirectory, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException exception) {
            log.warn("Atomic directory move is unavailable for job {}; using a regular move", jobId);
            Files.move(temporaryDirectory, jobDirectory);
        }
    }

    /** Removes leftover staging files and preserves cleanup failures on the original error. */
    private void cleanupTemporaryDirectory(
            Path temporaryDirectory, String jobId, Exception originalException) {
        if (temporaryDirectory == null || !Files.exists(temporaryDirectory)) {
            return;
        }
        List<Path> temporaryFiles;
        try (Stream<Path> files = Files.list(temporaryDirectory)) {
            temporaryFiles = files.toList();
        } catch (IOException cleanupException) {
            originalException.addSuppressed(cleanupException);
            log.error("Could not list staging files while cleaning up job {}", jobId, cleanupException);
            return;
        }
        try {
            for (Path file : temporaryFiles) {
                Files.deleteIfExists(file);
            }
            Files.deleteIfExists(temporaryDirectory);
        } catch (IOException cleanupException) {
            originalException.addSuppressed(cleanupException);
            log.error("Could not fully clean up the staging directory for job {}", jobId, cleanupException);
        }
    }
}
