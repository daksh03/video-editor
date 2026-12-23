package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.RecordingInfo;
import com.ai.video.editor.facade.FrameExtractionFacade;
import com.ai.video.editor.facade.RecordingDiscoveryFacade;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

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
    private final RecordingDiscoveryFacade recordingDiscoveryFacade;
    private final Path recordingDirectory;
    private final Path jobsDirectory;
    private final String ffmpegPath;
    private final long ffmpegTimeoutMs;

    public FrameExtractionFacadeImpl(
            RecordingDiscoveryFacade recordingDiscoveryFacade,
            @Value("${video.recording.path:recordings}") String recordingPath,
            @Value("${video.jobs.directory:jobs}") String jobsPath,
            @Value("${video.ffmpeg.path:ffmpeg}") String ffmpegPath,
            @Value("${video.ffmpeg.timeout-ms:120000}") long ffmpegTimeoutMs) {
        if (ffmpegTimeoutMs <= 0) {
            throw new IllegalArgumentException("ffmpeg timeout must be greater than zero");
        }
        this.recordingDiscoveryFacade = recordingDiscoveryFacade;
        this.recordingDirectory = Path.of(recordingPath).toAbsolutePath().normalize();
        this.jobsDirectory = Path.of(jobsPath).toAbsolutePath().normalize();
        this.ffmpegPath = ffmpegPath;
        this.ffmpegTimeoutMs = ffmpegTimeoutMs;
    }

    @Override
    public List<Path> extractFrames(String jobId, String recordingFileName, List<Double> timestampsSeconds)
            throws IOException {
        validateRequest(jobId, recordingFileName, timestampsSeconds);

        Path recording = resolveRecording(recordingFileName);
        Path jobDirectory = resolveJobDirectory(jobId);
        Path framesDirectory = jobDirectory.resolve("frames");
        Files.createDirectories(framesDirectory);
        Path realFramesDirectory = framesDirectory.toRealPath();
        if (!realFramesDirectory.startsWith(jobDirectory)) {
            throw new IOException("Frames directory must be inside the video job directory");
        }

        List<Path> extractedFrames = new ArrayList<>(timestampsSeconds.size());
        for (int index = 0; index < timestampsSeconds.size(); index++) {
            double timestamp = timestampsSeconds.get(index);
            Path validatedRecording = resolveRecording(recordingFileName);
            if (!validatedRecording.equals(recording)) {
                throw new IOException("Selected recording changed during frame extraction");
            }
            Path target = realFramesDirectory.resolve(String.format(Locale.ROOT, "frame-%04d.png", index));
            extractFrame(validatedRecording, timestamp, target);
            extractedFrames.add(target);
        }
        return List.copyOf(extractedFrames);
    }

    private void validateRequest(String jobId, String recordingFileName, List<Double> timestampsSeconds) {
        if (jobId == null || !jobId.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new IllegalArgumentException("A valid jobId is required");
        }
        if (recordingFileName == null || recordingFileName.isBlank()
                || ".".equals(recordingFileName) || "..".equals(recordingFileName)
                || recordingFileName.contains("/") || recordingFileName.contains("\\")
                || recordingFileName.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("A recording filename is required");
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

    private Path resolveRecording(String fileName) throws IOException {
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
        return realRecording;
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
