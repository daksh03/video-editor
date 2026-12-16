package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.VideoJobRequest;
import com.ai.video.editor.dto.VideoJobResponse;
import com.ai.video.editor.enums.VideoJobStatus;
import com.ai.video.editor.facade.VideoJobFacade;
import lombok.extern.slf4j.Slf4j;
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
    private static final String CHESS_RESPONSE_FILE = "chess-agent-response.json";
    private static final String STATUS_FILE = "status.json";
    private static final String JOBS_LOCK_FILE = ".jobs.lock";

    private final ObjectMapper objectMapper;
    private final Path jobsDirectory;

    public VideoJobFacadeImpl(
            ObjectMapper objectMapper,
            @Value("${video.jobs.directory:jobs}") String jobsDirectory) {
        this.objectMapper = objectMapper;
        this.jobsDirectory = Path.of(jobsDirectory).toAbsolutePath().normalize();
    }

    /**
     * Accepts a request if neither its job ID nor recording filename is already in use.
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
        String recordingFileName = getRecordingFileName(request.getRecordingFile());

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
                    log.warn("Rejecting video job because jobId {} already exists", jobId);
                    throw new ResponseStatusException(
                            HttpStatus.CONFLICT, "A job with this jobId already exists");
                }
                if (hasRecordingFileName(recordingFileName)) {
                    log.warn("Rejecting video job {} because its recording filename is already in use", jobId);
                    throw new ResponseStatusException(
                            HttpStatus.CONFLICT, "A job with this recording filename already exists");
                }

                temporaryDirectory = Files.createTempDirectory(jobsDirectory, ".tmp-job-");
                objectMapper.writerWithDefaultPrettyPrinter()
                        .writeValue(temporaryDirectory.resolve(REQUEST_FILE).toFile(), request);
                objectMapper.writerWithDefaultPrettyPrinter()
                        .writeValue(temporaryDirectory.resolve(CHESS_RESPONSE_FILE).toFile(), request.getChessResponse());
                writeStatus(temporaryDirectory, jobId, recordingFileName, VideoJobStatus.RECEIVED);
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
        return new VideoJobResponse(jobId, VideoJobStatus.RECEIVED, "Job accepted");
    }

    /**
     * Extracts a path-independent recording name, accepting both Windows and Unix separators.
     */
    private String getRecordingFileName(String recordingFile) {
        if (recordingFile == null || recordingFile.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A recordingFile is required");
        }
        String normalizedPath = recordingFile.trim().replace('\\', '/');
        String fileName = normalizedPath.substring(normalizedPath.lastIndexOf('/') + 1);
        if (fileName.isBlank() || fileName.equals(".") || fileName.equals("..")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A recording filename is required");
        }
        return fileName;
    }

    /**
     * Checks committed job metadata for a case-insensitive filename match.
     * The caller holds the jobs-directory lock while checking and committing a job.
     */
    private boolean hasRecordingFileName(String recordingFileName) throws IOException {
        try (Stream<Path> jobDirectories = Files.list(jobsDirectory)) {
            for (Path jobDirectory : jobDirectories
                    .filter(Files::isDirectory)
                    .filter(path -> !path.getFileName().toString().startsWith("."))
                    .toList()) {
                Path statusFile = jobDirectory.resolve(STATUS_FILE);
                if (!Files.isRegularFile(statusFile)) {
                    continue;
                }
                Map<?, ?> status = objectMapper.readValue(statusFile.toFile(), Map.class);
                Object existingFileName = status.get("recordingFileName");
                if (existingFileName instanceof String name && name.equalsIgnoreCase(recordingFileName)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Writes the initial or updated status together with metadata used for duplicate checks. */
    private void writeStatus(
            Path jobDirectory, String jobId, String recordingFileName, VideoJobStatus status) throws IOException {
        objectMapper.writerWithDefaultPrettyPrinter()
                .writeValue(jobDirectory.resolve(STATUS_FILE).toFile(),
                        Map.of("jobId", jobId, "recordingFileName", recordingFileName, "status", status));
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
