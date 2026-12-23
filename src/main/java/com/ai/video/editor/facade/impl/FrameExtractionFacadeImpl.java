package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.RecordingInfo;
import com.ai.video.editor.dto.VideoJobMetadata;
import com.ai.video.editor.facade.FrameExtractionFacade;
import com.ai.video.editor.facade.RecordingDiscoveryFacade;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

@Service
@Slf4j
public class FrameExtractionFacadeImpl implements FrameExtractionFacade {
    private final ObjectMapper objectMapper;
    private final RecordingDiscoveryFacade recordingDiscoveryFacade;
    private final Path recordingDirectory;
    private final Path jobsDirectory;
    private final String ffmpegPath;
    private final long ffmpegTimeoutMs;

    public FrameExtractionFacadeImpl(
            ObjectMapper objectMapper,
            RecordingDiscoveryFacade recordingDiscoveryFacade,
            @Value("${video.recording.path:recordings}") String recordingPath,
            @Value("${video.jobs.directory:jobs}") String jobsPath,
            @Value("${video.ffmpeg.path:ffmpeg}") String ffmpegPath,
            @Value("${video.ffmpeg.timeout-ms:120000}") long ffmpegTimeoutMs) {
        if (ffmpegTimeoutMs <= 0) {
            throw new IllegalArgumentException("ffmpeg timeout must be greater than zero");
        }
        this.objectMapper = objectMapper;
        this.recordingDiscoveryFacade = recordingDiscoveryFacade;
        this.recordingDirectory = Path.of(recordingPath).toAbsolutePath().normalize();
        this.jobsDirectory = Path.of(jobsPath).toAbsolutePath().normalize();
        this.ffmpegPath = ffmpegPath;
        this.ffmpegTimeoutMs = ffmpegTimeoutMs;
    }

    @Override
    public List<Path> extractFrames(String jobId, List<Double> timestampsSeconds) throws IOException {
        validateRequest(jobId, timestampsSeconds);
        Path jobDirectory = resolveJobDirectory(jobId);
        VideoJobMetadata metadata = readJobMetadata(jobDirectory);
        Path recording = resolveRecording(metadata);
        Path workingDirectory = createJobDirectory(jobDirectory, "working");
        Path framesDirectory = createJobDirectory(workingDirectory, "frames");
        createJobDirectory(jobDirectory, "output");

        List<Path> extractedFrames = new ArrayList<>(timestampsSeconds.size());
        for (int index = 0; index < timestampsSeconds.size(); index++) {
            double timestamp = timestampsSeconds.get(index);
            Path validatedRecording = resolveRecording(metadata);
            if (!validatedRecording.equals(recording)) {
                throw new IOException("Selected recording changed during frame extraction");
            }
            Path target = framesDirectory.resolve(String.format(Locale.ROOT, "frame-%04d.png", index));
            extractFrame(validatedRecording, timestamp, target);
            extractedFrames.add(target);
        }
        return List.copyOf(extractedFrames);
    }

    private void validateRequest(String jobId, List<Double> timestampsSeconds) {
        if (jobId == null || !jobId.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new IllegalArgumentException("A valid jobId is required");
        }
        if (timestampsSeconds == null || timestampsSeconds.isEmpty()) {
            throw new IllegalArgumentException("At least one frame timestamp is required");
        }
        for (Double timestamp : timestampsSeconds) {
            if (timestamp == null || !Double.isFinite(timestamp) || timestamp < 0) {
                throw new IllegalArgumentException("Frame timestamps must be finite non-negative values");
            }
        }
    }

    private VideoJobMetadata readJobMetadata(Path jobDirectory) throws IOException {
        Path metadataFile = jobDirectory.resolve("metadata.json");
        if (!Files.isRegularFile(metadataFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Video job metadata was not found");
        }
        VideoJobMetadata metadata = objectMapper.readValue(metadataFile.toFile(), VideoJobMetadata.class);
        if (metadata == null || metadata.recording() == null) {
            throw new IOException("Video job does not have an associated recording");
        }
        return metadata;
    }

    private Path resolveRecording(VideoJobMetadata metadata) throws IOException {
        RecordingInfo associatedRecording = metadata.recording();
        String fileName = associatedRecording.getFileName();
        if (fileName == null || fileName.isBlank()
                || ".".equals(fileName) || "..".equals(fileName)
                || fileName.contains("/") || fileName.contains("\\")
                || fileName.indexOf('\0') >= 0) {
            throw new IOException("Job metadata does not contain a valid recording filename");
        }

        RecordingInfo recording = recordingDiscoveryFacade.discoverRecordings().stream()
                .filter(item -> fileName.equals(item.getFileName()))
                .findFirst()
                .orElseThrow(() -> new IOException("Recording was not found in the configured recordings directory"));

        Path realDirectory = recordingDirectory.toRealPath();
        Path realRecording = Path.of(recording.getFilePath()).toRealPath();
        if (!realRecording.startsWith(realDirectory)
                || !Files.isRegularFile(realRecording, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Recording must be a regular file inside the configured recordings directory");
        }
        if (associatedRecording.getFilePath() == null) {
            throw new IOException("Job metadata does not contain a recording path");
        }
        Path associatedPath = Path.of(associatedRecording.getFilePath()).toAbsolutePath().normalize();
        if (!realRecording.equals(associatedPath)
                || recording.getFileSize() != associatedRecording.getFileSize()
                || recording.getLastModified() != associatedRecording.getLastModified()) {
            throw new IOException("The job's associated recording has changed since selection");
        }
        return realRecording;
    }

    private Path createJobDirectory(Path parent, String directoryName) throws IOException {
        Path directory = parent.resolve(directoryName);
        if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Job working path must be a directory inside the job directory");
            }
        } else {
            Files.createDirectory(directory);
        }
        Path realDirectory = directory.toRealPath();
        if (!realDirectory.startsWith(parent)) {
            throw new IOException("Job working path must remain inside the job directory");
        }
        return realDirectory;
    }

    private Path resolveJobDirectory(String jobId) throws IOException {
        Path realJobsDirectory = jobsDirectory.toRealPath();
        Path candidate = jobsDirectory.resolve(jobId).normalize();
        if (!candidate.startsWith(jobsDirectory) || !Files.isDirectory(candidate)) {
            throw new IOException("Video job was not found");
        }
        Path realJobDirectory = candidate.toRealPath();
        if (!realJobDirectory.startsWith(realJobsDirectory)) {
            throw new IOException("Video job directory must be inside the configured jobs directory");
        }
        return realJobDirectory;
    }

    private void extractFrame(Path recording, double timestamp, Path target) throws IOException {
        Path temporaryFrame = Files.createTempFile(target.getParent(), ".frame-", ".png");
        Path processOutput = Files.createTempFile(target.getParent(), ".ffmpeg-", ".log");
        try {
            Process process = new ProcessBuilder(
                    ffmpegPath,
                    "-nostdin",
                    "-hide_banner",
                    "-loglevel", "error",
                    "-y",
                    "-i", recording.toString(),
                    "-ss", Double.toString(timestamp),
                    "-frames:v", "1",
                    temporaryFrame.toString())
                    .redirectErrorStream(true)
                    .redirectOutput(processOutput.toFile())
                    .start();

            try {
                if (!process.waitFor(ffmpegTimeoutMs, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly();
                    process.waitFor();
                    throw new IOException("ffmpeg timed out after " + ffmpegTimeoutMs + " ms");
                }
            } catch (InterruptedException exception) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for ffmpeg", exception);
            }

            if (process.exitValue() != 0 || Files.size(temporaryFrame) == 0) {
                String output = Files.readString(processOutput);
                log.warn("ffmpeg failed to extract frame at {} seconds: {}", timestamp, output.trim());
                throw new IOException("ffmpeg could not extract a frame at " + timestamp + " seconds");
            }
            moveFrame(temporaryFrame, target);
        } finally {
            Files.deleteIfExists(temporaryFrame);
            Files.deleteIfExists(processOutput);
        }
    }

    private void moveFrame(Path temporaryFrame, Path target) throws IOException {
        try {
            Files.move(temporaryFrame, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(temporaryFrame, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
