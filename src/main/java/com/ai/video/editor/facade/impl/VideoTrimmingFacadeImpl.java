package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.GameplaySegment;
import com.ai.video.editor.dto.GameplaySegmentResult;
import com.ai.video.editor.dto.RecordingInfo;
import com.ai.video.editor.dto.TrimmedSegment;
import com.ai.video.editor.dto.VideoJobMetadata;
import com.ai.video.editor.dto.VideoTrimmingResult;
import com.ai.video.editor.facade.RecordingDiscoveryFacade;
import com.ai.video.editor.facade.VideoTrimmingFacade;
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
public class VideoTrimmingFacadeImpl implements VideoTrimmingFacade {
    private final ObjectMapper objectMapper;
    private final RecordingDiscoveryFacade recordingDiscoveryFacade;
    private final Path recordingDirectory;
    private final Path jobsDirectory;
    private final String ffmpegPath;
    private final long ffmpegTimeoutMs;
    private final double paddingBeforeSeconds;
    private final double paddingAfterSeconds;
    private final double sampleIntervalSeconds;

    public VideoTrimmingFacadeImpl(
            ObjectMapper objectMapper,
            RecordingDiscoveryFacade recordingDiscoveryFacade,
            @Value("${video.recording.path:recordings}") String recordingPath,
            @Value("${video.jobs.directory:jobs}") String jobsPath,
            @Value("${video.ffmpeg.path:ffmpeg}") String ffmpegPath,
            @Value("${video.ffmpeg.timeout-ms:120000}") long ffmpegTimeoutMs,
            @Value("${video.trimming.padding-before-seconds:2}") double paddingBeforeSeconds,
            @Value("${video.trimming.padding-after-seconds:2}") double paddingAfterSeconds,
            @Value("${video.screen-sampling.interval-seconds:10}") double sampleIntervalSeconds) {
        validateConfiguration(
                ffmpegTimeoutMs, paddingBeforeSeconds, paddingAfterSeconds, sampleIntervalSeconds);
        this.objectMapper = objectMapper;
        this.recordingDiscoveryFacade = recordingDiscoveryFacade;
        this.recordingDirectory = Path.of(recordingPath).toAbsolutePath().normalize();
        this.jobsDirectory = Path.of(jobsPath).toAbsolutePath().normalize();
        this.ffmpegPath = ffmpegPath;
        this.ffmpegTimeoutMs = ffmpegTimeoutMs;
        this.paddingBeforeSeconds = paddingBeforeSeconds;
        this.paddingAfterSeconds = paddingAfterSeconds;
        this.sampleIntervalSeconds = sampleIntervalSeconds;
    }

    @Override
    public VideoTrimmingResult trimGameplaySegments(String jobId) throws IOException {
        validateJobId(jobId);
        Path jobDirectory = resolveJobDirectory(jobId);
        Path workingDirectory = resolveWorkingDirectory(jobDirectory);
        GameplaySegmentResult segments = readGameplaySegments(workingDirectory, jobId);
        VideoJobMetadata metadata = readJobMetadata(jobDirectory);
        Path recording = resolveRecording(metadata);
        double recordingDuration = metadata.videoMetadata().getDurationSeconds();
        validateRecordingDuration(recordingDuration);

        Path outputDirectory = createTrimmedSegmentsDirectory(workingDirectory);
        List<StagedClip> stagedClips = new ArrayList<>();
        try {
            List<TrimmedSegment> manifestClips = new ArrayList<>(segments.segments().size());
            for (int index = 0; index < segments.segments().size(); index++) {
                GameplaySegment segment = segments.segments().get(index);
                validateSegment(segment, recordingDuration, index + 1);
                double start = Math.max(0, segment.startTimeSeconds() - paddingBeforeSeconds);
                double end = Math.min(
                        recordingDuration, segment.endTimeSeconds() + paddingAfterSeconds);
                if (!Double.isFinite(start) || !Double.isFinite(end) || end <= start) {
                    throw new IOException("Gameplay segment has an invalid padded time range");
                }

                String fileName = String.format(Locale.ROOT, "segment-%04d.mp4", segment.segmentNumber());
                Path target = outputDirectory.resolve(fileName);
                validateOutputTarget(target);
                Path temporaryClip = trimClip(recording, outputDirectory, start, end - start);
                stagedClips.add(new StagedClip(temporaryClip, target));
                manifestClips.add(new TrimmedSegment(fileName, start, end, end - start));
            }

            for (StagedClip stagedClip : stagedClips) {
                moveClip(stagedClip.temporaryPath(), stagedClip.targetPath());
            }
            VideoTrimmingResult result = new VideoTrimmingResult(
                    jobId, manifestClips.size(), List.copyOf(manifestClips));
            saveManifest(outputDirectory, result);
            log.info("Trimmed {} gameplay segments for video job {}", result.clipCount(), jobId);
            return result;
        } finally {
            for (StagedClip stagedClip : stagedClips) {
                Files.deleteIfExists(stagedClip.temporaryPath());
            }
        }
    }

    private GameplaySegmentResult readGameplaySegments(Path workingDirectory, String jobId) throws IOException {
        Path segmentFile = workingDirectory.resolve("gameplay-segments.json");
        if (!Files.isRegularFile(segmentFile, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(segmentFile)) {
            throw new IOException("Gameplay-segment results were not found for this video job");
        }
        GameplaySegmentResult result =
                objectMapper.readValue(segmentFile.toFile(), GameplaySegmentResult.class);
        if (result == null || result.segments() == null || !jobId.equals(result.jobId())) {
            throw new IOException("Gameplay-segment results are invalid");
        }
        return result;
    }

    private VideoJobMetadata readJobMetadata(Path jobDirectory) throws IOException {
        Path metadataFile = jobDirectory.resolve("metadata.json");
        if (!Files.isRegularFile(metadataFile, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(metadataFile)) {
            throw new IOException("Video job metadata was not found");
        }
        VideoJobMetadata metadata = objectMapper.readValue(metadataFile.toFile(), VideoJobMetadata.class);
        if (metadata == null || metadata.recording() == null || metadata.videoMetadata() == null) {
            throw new IOException("Video job does not have an associated recording and duration");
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
                .orElseThrow(() -> new IOException(
                        "Recording was not found in the configured recordings directory"));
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

    private Path createTrimmedSegmentsDirectory(Path workingDirectory) throws IOException {
        Path outputDirectory = workingDirectory.resolve("trimmed-segments");
        if (Files.exists(outputDirectory, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(outputDirectory)
                    || !Files.isDirectory(outputDirectory, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Trimmed-segments output path must be a directory inside the job");
            }
        } else {
            Files.createDirectory(outputDirectory);
        }
        Path realOutputDirectory = outputDirectory.toRealPath();
        if (!realOutputDirectory.startsWith(workingDirectory)) {
            throw new IOException("Trimmed-segments output directory is outside the job working directory");
        }
        return realOutputDirectory;
    }

    private Path trimClip(Path recording, Path outputDirectory, double start, double duration)
            throws IOException {
        Path temporaryClip = Files.createTempFile(outputDirectory, ".trim-", ".mp4");
        Path processOutput = Files.createTempFile(outputDirectory, ".ffmpeg-", ".log");
        try {
            Process process = new ProcessBuilder(
                    ffmpegPath,
                    "-nostdin",
                    "-hide_banner",
                    "-loglevel", "error",
                    "-y",
                    "-ss", Double.toString(start),
                    "-i", recording.toString(),
                    "-t", Double.toString(duration),
                    "-map", "0:v:0",
                    "-map", "0:a?",
                    "-c:v", "libx264",
                    "-c:a", "aac",
                    "-movflags", "+faststart",
                    temporaryClip.toString())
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

            if (process.exitValue() != 0 || Files.size(temporaryClip) == 0) {
                String output = Files.readString(processOutput);
                log.warn("ffmpeg failed to trim segment at {} seconds for {}: {}",
                        start, recording.getFileName(), output.trim());
                throw new IOException("ffmpeg could not trim gameplay segment starting at " + start + " seconds");
            }
            return temporaryClip;
        } catch (IOException | RuntimeException exception) {
            Files.deleteIfExists(temporaryClip);
            throw exception;
        } finally {
            Files.deleteIfExists(processOutput);
        }
    }

    private void saveManifest(Path outputDirectory, VideoTrimmingResult result) throws IOException {
        Path manifest = outputDirectory.resolve("manifest.json");
        if (Files.isSymbolicLink(manifest)
                || (Files.exists(manifest, LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("Trimmed-segments manifest path must be a regular file");
        }
        Path temporaryManifest = Files.createTempFile(outputDirectory, ".manifest-", ".json");
        try {
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(temporaryManifest.toFile(), result);
            try {
                Files.move(temporaryManifest, manifest,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporaryManifest, manifest, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporaryManifest);
        }
    }

    private void validateSegment(GameplaySegment segment, double recordingDuration, int expectedNumber)
            throws IOException {
        if (segment == null
                || segment.segmentNumber() != expectedNumber
                || !Double.isFinite(segment.startTimeSeconds())
                || !Double.isFinite(segment.endTimeSeconds())
                || !Double.isFinite(segment.durationSeconds())
                || segment.startTimeSeconds() < 0
                || segment.durationSeconds() <= 0
                || segment.endTimeSeconds() <= segment.startTimeSeconds()
                || segment.startTimeSeconds() >= recordingDuration
                || segment.endTimeSeconds() > recordingDuration + sampleIntervalSeconds
                || Math.abs((segment.endTimeSeconds() - segment.startTimeSeconds())
                - segment.durationSeconds()) > 0.001) {
            throw new IOException("Gameplay-segment results contain an invalid timestamp range");
        }
    }

    private void validateRecordingDuration(double duration) throws IOException {
        if (!Double.isFinite(duration) || duration <= 0) {
            throw new IOException("Video metadata does not contain a valid recording duration");
        }
    }

    private void validateOutputTarget(Path target) throws IOException {
        if (Files.isSymbolicLink(target)
                || (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("Trimmed clip path must be a regular file inside the output directory");
        }
    }

    private void moveClip(Path temporaryClip, Path target) throws IOException {
        try {
            Files.move(temporaryClip, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(temporaryClip, target, StandardCopyOption.REPLACE_EXISTING);
        }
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

    private Path resolveWorkingDirectory(Path jobDirectory) throws IOException {
        Path workingDirectory = jobDirectory.resolve("working");
        if (!Files.isDirectory(workingDirectory, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(workingDirectory)) {
            throw new IOException("Video job working directory was not found");
        }
        Path realWorkingDirectory = workingDirectory.toRealPath();
        if (!realWorkingDirectory.startsWith(jobDirectory)) {
            throw new IOException("Video job working directory is outside the job directory");
        }
        return realWorkingDirectory;
    }

    private void validateJobId(String jobId) {
        if (jobId == null || !jobId.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new IllegalArgumentException("A valid jobId is required");
        }
    }

    private void validateConfiguration(
            long timeoutMs, double paddingBefore, double paddingAfter, double sampleInterval) {
        if (timeoutMs <= 0) {
            throw new IllegalArgumentException("ffmpeg timeout must be greater than zero");
        }
        if (!Double.isFinite(paddingBefore) || paddingBefore < 0
                || !Double.isFinite(paddingAfter) || paddingAfter < 0) {
            throw new IllegalArgumentException("Gameplay trimming padding must be finite and non-negative");
        }
        if (!Double.isFinite(sampleInterval) || sampleInterval <= 0) {
            throw new IllegalArgumentException("Screen sampling interval must be greater than zero");
        }
    }

    private record StagedClip(Path temporaryPath, Path targetPath) {
    }
}
