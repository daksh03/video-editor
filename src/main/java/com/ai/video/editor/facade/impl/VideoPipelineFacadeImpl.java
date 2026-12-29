package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.GameplaySegmentResult;
import com.ai.video.editor.dto.ScreenDetectionResult;
import com.ai.video.editor.dto.ScreenSamplingResult;
import com.ai.video.editor.dto.ShortVideoRenderResult;
import com.ai.video.editor.dto.VideoTrimmingResult;
import com.ai.video.editor.enums.VideoJobStatus;
import com.ai.video.editor.facade.GameplaySegmentFacade;
import com.ai.video.editor.facade.ScreenDetectionFacade;
import com.ai.video.editor.facade.ScreenSamplingFacade;
import com.ai.video.editor.facade.ShortVideoRenderingFacade;
import com.ai.video.editor.facade.VideoPipelineFacade;
import com.ai.video.editor.facade.VideoTrimmingFacade;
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
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;

@Service
@Slf4j
public class VideoPipelineFacadeImpl implements VideoPipelineFacade {
    private final ObjectMapper objectMapper;
    private final Path jobsDirectory;
    private final ScreenSamplingFacade screenSamplingFacade;
    private final ScreenDetectionFacade screenDetectionFacade;
    private final GameplaySegmentFacade gameplaySegmentFacade;
    private final VideoTrimmingFacade videoTrimmingFacade;
    private final ShortVideoRenderingFacade shortVideoRenderingFacade;

    public VideoPipelineFacadeImpl(
            ObjectMapper objectMapper,
            @Value("${video.jobs.directory:jobs}") String jobsPath,
            ScreenSamplingFacade screenSamplingFacade,
            ScreenDetectionFacade screenDetectionFacade,
            GameplaySegmentFacade gameplaySegmentFacade,
            VideoTrimmingFacade videoTrimmingFacade,
            ShortVideoRenderingFacade shortVideoRenderingFacade) {
        this.objectMapper = objectMapper;
        this.jobsDirectory = Path.of(jobsPath).toAbsolutePath().normalize();
        this.screenSamplingFacade = screenSamplingFacade;
        this.screenDetectionFacade = screenDetectionFacade;
        this.gameplaySegmentFacade = gameplaySegmentFacade;
        this.videoTrimmingFacade = videoTrimmingFacade;
        this.shortVideoRenderingFacade = shortVideoRenderingFacade;
    }

    @Override
    public synchronized ShortVideoRenderResult processJob(String jobId) throws IOException {
        validateJobId(jobId);
        Path jobDirectory = resolveJobDirectory(jobId);
        Path lockPath = jobDirectory.resolve(".pipeline.lock");
        if (Files.isSymbolicLink(lockPath)) {
            throw new IOException("Video pipeline lock path must be a regular job file");
        }
        try (FileChannel lockChannel = FileChannel.open(
                     lockPath, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
             FileLock pipelineLock = lockChannel.lock()) {
            if (!pipelineLock.isValid()) {
                throw new IOException("Could not acquire the video pipeline job lock");
            }
            return processLocked(jobId, jobDirectory);
        }
    }

    private ShortVideoRenderResult processLocked(String jobId, Path jobDirectory) throws IOException {
        VideoJobStatus currentStatus = readStatus(jobDirectory);
        if (currentStatus != VideoJobStatus.RECORDING_SELECTED
                && currentStatus != VideoJobStatus.FAILED
                && currentStatus != VideoJobStatus.PROCESSING
                && currentStatus != VideoJobStatus.READY_FOR_REVIEW) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Select a recording before starting video processing");
        }

        writeStatus(jobDirectory, jobId, VideoJobStatus.PROCESSING, null);
        try {
            ensureScreenResults(jobDirectory, jobId);
            GameplaySegmentResult segments = gameplaySegmentFacade.detectGameplaySegments(jobId);
            if (segments.segments() == null || segments.segments().isEmpty()) {
                throw new IOException("No CHESS_GAME intervals were detected; no final video was rendered");
            }
            VideoTrimmingResult trimmed = videoTrimmingFacade.trimGameplaySegments(jobId);
            if (!"COMPLETED".equals(trimmed.status())) {
                throw new IOException("Gameplay trimming produced no usable content: " + trimmed.status());
            }

            ShortVideoRenderResult rendered = shortVideoRenderingFacade.renderShort(jobId, trimmed);
            writeStatus(jobDirectory, jobId, VideoJobStatus.READY_FOR_REVIEW, null);
            return rendered;
        } catch (IOException | RuntimeException exception) {
            try {
                writeStatus(jobDirectory, jobId, VideoJobStatus.FAILED, exception.getMessage());
            } catch (IOException statusException) {
                exception.addSuppressed(statusException);
                log.error("Could not save failed status for video job {}", jobId, statusException);
            }
            log.error("End-to-end video processing failed for job {}", jobId, exception);
            throw exception;
        }
    }

    private void ensureScreenResults(Path jobDirectory, String jobId) throws IOException {
        Path workingDirectory = resolveOptionalWorkingDirectory(jobDirectory);
        Path detectionsFile = workingDirectory == null
                ? null
                : workingDirectory.resolve("screen-detection.json");
        if (detectionsFile != null && Files.exists(detectionsFile, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(detectionsFile, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(detectionsFile)) {
                throw new IOException("Saved screen-detection results are not a regular job file");
            }
            ScreenDetectionResult saved = objectMapper.readValue(
                    detectionsFile.toFile(), ScreenDetectionResult.class);
            if (saved == null || !jobId.equals(saved.jobId())
                    || saved.frames() == null || saved.frames().isEmpty()) {
                throw new IOException("Saved screen-detection results are invalid");
            }
            log.info("Reusing {} saved screen classifications for video job {}", saved.frames().size(), jobId);
            return;
        }

        Path samplesDirectory = workingDirectory == null
                ? null
                : workingDirectory.resolve("screen-samples");
        if (samplesDirectory != null && Files.exists(samplesDirectory, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(samplesDirectory, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(samplesDirectory)
                    || !samplesDirectory.toRealPath().startsWith(workingDirectory)) {
                throw new IOException("Saved screen-sampling directory is outside the job working directory");
            }
        }
        Path manifestFile = samplesDirectory == null ? null : samplesDirectory.resolve("manifest.json");
        if (manifestFile != null && Files.exists(manifestFile, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(manifestFile)) {
                throw new IOException("Saved screen-sampling manifest is not a regular job file");
            }
            ScreenSamplingResult saved = objectMapper.readValue(
                    manifestFile.toFile(), ScreenSamplingResult.class);
            if (saved == null || saved.frames() == null || saved.frames().isEmpty()) {
                throw new IOException("Saved screen-sampling manifest is invalid");
            }
            for (ScreenSamplingResult.FrameSample frame : saved.frames()) {
                if (frame == null || frame.fileName() == null || frame.fileName().isBlank()
                        || !Path.of(frame.fileName()).getFileName().toString().equals(frame.fileName())
                        || frame.fileName().contains("\\")
                        || !Double.isFinite(frame.timestampSeconds()) || frame.timestampSeconds() < 0) {
                    throw new IOException("Saved screen-sampling manifest contains an invalid frame");
                }
                Path sample = samplesDirectory.resolve(frame.fileName());
                if (!Files.isRegularFile(sample, LinkOption.NOFOLLOW_LINKS)
                        || Files.isSymbolicLink(sample)
                        || !sample.toRealPath().startsWith(samplesDirectory.toRealPath())) {
                    throw new IOException("A saved screen-sampling image is missing or outside the job directory");
                }
            }
            log.info("Reusing {} saved screen samples for video job {}", saved.frames().size(), jobId);
        } else {
            ScreenSamplingResult sampled = screenSamplingFacade.sampleScreens(jobId);
            if (sampled.frames() == null || sampled.frames().isEmpty()) {
                throw new IOException("Screen sampling did not produce any frames");
            }
        }

        ScreenDetectionResult detections = screenDetectionFacade.detectScreens(jobId);
        if (detections.frames() == null || detections.frames().isEmpty()) {
            throw new IOException("Screen detection did not produce any classifications");
        }
    }

    private Path resolveOptionalWorkingDirectory(Path jobDirectory) throws IOException {
        Path workingDirectory = jobDirectory.resolve("working");
        if (!Files.exists(workingDirectory, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        if (!Files.isDirectory(workingDirectory, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(workingDirectory)) {
            throw new IOException("Video job working path must be a directory inside the job");
        }
        Path realWorkingDirectory = workingDirectory.toRealPath();
        if (!realWorkingDirectory.startsWith(jobDirectory)) {
            throw new IOException("Video job working directory is outside the job directory");
        }
        return realWorkingDirectory;
    }

    private VideoJobStatus readStatus(Path jobDirectory) throws IOException {
        Path statusFile = jobDirectory.resolve("status.json");
        if (!Files.isRegularFile(statusFile, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(statusFile)) {
            throw new IOException("Video job status was not found");
        }
        Map<?, ?> document = objectMapper.readValue(statusFile.toFile(), Map.class);
        Object value = document.get("status");
        if (!(value instanceof String statusName)) {
            throw new IOException("Video job status is invalid");
        }
        try {
            return VideoJobStatus.valueOf(statusName);
        } catch (IllegalArgumentException exception) {
            throw new IOException("Video job status is not recognized", exception);
        }
    }

    private void writeStatus(
            Path jobDirectory, String jobId, VideoJobStatus status, String failure) throws IOException {
        Path target = jobDirectory.resolve("status.json");
        if (Files.isSymbolicLink(target)
                || Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Video job status path must be a regular file");
        }
        Path temporaryFile = Files.createTempFile(jobDirectory, ".status-", ".json");
        try {
            Map<String, Object> statusDocument = failure == null
                    ? Map.of("jobId", jobId, "status", status)
                    : Map.of("jobId", jobId, "status", status, "failure", failure);
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(temporaryFile.toFile(), statusDocument);
            try {
                Files.move(temporaryFile, target,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporaryFile, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporaryFile);
        }
    }

    private Path resolveJobDirectory(String jobId) throws IOException {
        Path realJobsDirectory = jobsDirectory.toRealPath();
        Path candidate = jobsDirectory.resolve(jobId).normalize();
        if (!candidate.startsWith(jobsDirectory) || !Files.isDirectory(candidate)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Video job was not found");
        }
        Path realJobDirectory = candidate.toRealPath();
        if (!realJobDirectory.startsWith(realJobsDirectory)) {
            throw new IOException("Video job directory must be inside the configured jobs directory");
        }
        return realJobDirectory;
    }

    private void validateJobId(String jobId) {
        if (jobId == null || !jobId.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new IllegalArgumentException("A valid jobId is required");
        }
    }
}
