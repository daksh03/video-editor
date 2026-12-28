package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.GameplaySegment;
import com.ai.video.editor.dto.GameplaySegmentResult;
import com.ai.video.editor.dto.RecordingInfo;
import com.ai.video.editor.dto.ScreenDetectionResult;
import com.ai.video.editor.dto.ScreenFrameClassification;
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
import java.util.concurrent.TimeUnit;

@Service
@Slf4j
public class VideoTrimmingFacadeImpl implements VideoTrimmingFacade {
    private final ObjectMapper objectMapper;
    private final RecordingDiscoveryFacade recordingDiscoveryFacade;
    private final Path recordingDirectory;
    private final Path jobsDirectory;
    private final String ffmpegPath;
    private final long trimmingTimeoutMs;
    private final double paddingBeforeSeconds;
    private final double paddingAfterSeconds;
    private final double sampleIntervalSeconds;

    public VideoTrimmingFacadeImpl(
            ObjectMapper objectMapper,
            RecordingDiscoveryFacade recordingDiscoveryFacade,
            @Value("${video.recording.path:recordings}") String recordingPath,
            @Value("${video.jobs.directory:jobs}") String jobsPath,
            @Value("${video.ffmpeg.path:ffmpeg}") String ffmpegPath,
            @Value("${video.trimming.ffmpeg-timeout-ms:600000}") long trimmingTimeoutMs,
            @Value("${video.trimming.padding-before-seconds:2}") double paddingBeforeSeconds,
            @Value("${video.trimming.padding-after-seconds:2}") double paddingAfterSeconds,
            @Value("${video.screen-sampling.interval-seconds:10}") double sampleIntervalSeconds) {
        validateConfiguration(
                trimmingTimeoutMs, paddingBeforeSeconds, paddingAfterSeconds, sampleIntervalSeconds);
        this.objectMapper = objectMapper;
        this.recordingDiscoveryFacade = recordingDiscoveryFacade;
        this.recordingDirectory = Path.of(recordingPath).toAbsolutePath().normalize();
        this.jobsDirectory = Path.of(jobsPath).toAbsolutePath().normalize();
        this.ffmpegPath = ffmpegPath;
        this.trimmingTimeoutMs = trimmingTimeoutMs;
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
        Path outputVideo = outputDirectory.resolve("cleaned-video.mp4");
        validateOutputTarget(outputVideo);
        Path temporaryVideo = null;
        try {
            if (segments.segments().isEmpty()) {
                return saveEmptyResult(
                        outputDirectory, outputVideo, jobId, "NO_GAMEPLAY_SEGMENTS", 0);
            }

            ScreenDetectionResult detections = readScreenDetection(workingDirectory, jobId);
            List<TimeRange> excludedRanges = getExcludedScreenRanges(detections, recordingDuration);
            List<TimeRange> ranges = new ArrayList<>(segments.segments().size());
            double totalDuration = 0;
            for (int index = 0; index < segments.segments().size(); index++) {
                GameplaySegment segment = segments.segments().get(index);
                validateSegment(segment, recordingDuration, index + 1);
                double start = Math.max(0, segment.startTimeSeconds() - paddingBeforeSeconds);
                double end = Math.min(
                        recordingDuration, segment.endTimeSeconds() + paddingAfterSeconds);
                if (!Double.isFinite(start) || !Double.isFinite(end) || end <= start) {
                    throw new IOException("Gameplay segment has an invalid padded time range");
                }
                for (TimeRange range : subtractExcludedRanges(
                        new TimeRange(start, end), excludedRanges)) {
                    if (!ranges.isEmpty() && range.startSeconds() < ranges.getLast().endSeconds()) {
                        throw new IOException("Gameplay segments must be chronological and non-overlapping");
                    }
                    ranges.add(range);
                    totalDuration += range.endSeconds() - range.startSeconds();
                }
            }

            if (ranges.isEmpty()) {
                return saveEmptyResult(
                        outputDirectory, outputVideo, jobId, "NO_GAMEPLAY_CONTENT", 0);
            }
            temporaryVideo = trimAndConcat(recording, outputDirectory, ranges, metadata.videoMetadata().getAudioCodec());
            moveVideo(temporaryVideo, outputVideo);
            VideoTrimmingResult result = new VideoTrimmingResult(
                    jobId, "COMPLETED", outputVideo.getFileName().toString(),
                    totalDuration, segments.segments().size());
            saveManifest(outputDirectory, result);
            log.info("Combined {} gameplay segments into {} for video job {}",
                    result.includedGameplaySegmentCount(), result.outputFileName(), jobId);
            return result;
        } finally {
            if (temporaryVideo != null) {
                Files.deleteIfExists(temporaryVideo);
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

    private Path trimAndConcat(
            Path recording, Path outputDirectory, List<TimeRange> ranges, String audioCodec)
            throws IOException {
        Path temporaryVideo = Files.createTempFile(outputDirectory, ".trim-", ".mp4");
        Path processOutput = null;
        try {
            processOutput = Files.createTempFile(outputDirectory, ".ffmpeg-", ".log");
            List<String> command = buildConcatCommand(
                    recording, temporaryVideo, ranges, audioCodec != null && !audioCodec.isBlank());
            Process process = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(processOutput.toFile())
                    .start();

            try {
                if (!process.waitFor(trimmingTimeoutMs, TimeUnit.MILLISECONDS)) {
                    destroyAndWait(process);
                    throw new IOException("ffmpeg timed out after " + trimmingTimeoutMs + " ms");
                }
            } catch (InterruptedException exception) {
                destroyAndWait(process);
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for ffmpeg", exception);
            }

            if (process.exitValue() != 0 || Files.size(temporaryVideo) == 0) {
                String output = Files.readString(processOutput);
                log.warn("ffmpeg failed to combine gameplay segments from {} for {}: {}",
                        ranges, recording.getFileName(), output.trim());
                throw new IOException("ffmpeg could not combine gameplay segments");
            }
            return temporaryVideo;
        } catch (IOException | RuntimeException exception) {
            log.warn("FFmpeg trimming failed for gameplay ranges {} (timeout {} ms)",
                    ranges, trimmingTimeoutMs, exception);
            try {
                Files.deleteIfExists(temporaryVideo);
            } catch (IOException cleanupException) {
                exception.addSuppressed(cleanupException);
            }
            throw exception;
        } finally {
            if (processOutput != null) {
                Files.deleteIfExists(processOutput);
            }
        }
    }

    private List<String> buildConcatCommand(
            Path recording, Path output, List<TimeRange> ranges, boolean hasAudio) {
        List<String> command = new ArrayList<>();
        command.addAll(List.of(
                ffmpegPath,
                "-nostdin",
                "-hide_banner",
                "-loglevel", "error",
                "-y"));
        for (TimeRange range : ranges) {
            command.addAll(List.of(
                    "-ss", Double.toString(range.startSeconds()),
                    "-t", Double.toString(range.endSeconds() - range.startSeconds()),
                    "-i", recording.toString()));
        }

        StringBuilder filter = new StringBuilder();
        for (int index = 0; index < ranges.size(); index++) {
            filter.append('[').append(index).append(":v:0]")
                    .append("setpts=PTS-STARTPTS[v").append(index).append("];");
            if (hasAudio) {
                filter.append('[').append(index).append(":a:0]")
                        .append("aresample=async=1:first_pts=0,asetpts=PTS-STARTPTS[a")
                        .append(index).append("];");
            }
        }
        for (int index = 0; index < ranges.size(); index++) {
            filter.append("[v").append(index).append(']');
            if (hasAudio) {
                filter.append("[a").append(index).append(']');
            }
        }
        filter.append("concat=n=").append(ranges.size())
                .append(":v=1:a=").append(hasAudio ? 1 : 0)
                .append("[vout]");
        if (hasAudio) {
            filter.append("[aout]");
        }

        command.addAll(List.of("-filter_complex", filter.toString(), "-map", "[vout]"));
        if (hasAudio) {
            command.addAll(List.of("-map", "[aout]", "-c:a", "aac"));
        }
        command.addAll(List.of(
                "-c:v", "libx264",
                "-preset", "ultrafast",
                "-crf", "23",
                "-movflags", "+faststart",
                output.toString()));
        return command;
    }

    private ScreenDetectionResult readScreenDetection(Path workingDirectory, String jobId) throws IOException {
        Path detectionFile = workingDirectory.resolve("screen-detection.json");
        if (!Files.isRegularFile(detectionFile, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(detectionFile)) {
            throw new IOException("Screen-detection results were not found for this video job");
        }
        ScreenDetectionResult result =
                objectMapper.readValue(detectionFile.toFile(), ScreenDetectionResult.class);
        if (result == null || result.frames() == null || !jobId.equals(result.jobId())) {
            throw new IOException("Screen-detection results are invalid");
        }
        return result;
    }

    private List<TimeRange> getExcludedScreenRanges(
            ScreenDetectionResult detections, double recordingDuration) throws IOException {
        List<ScreenFrameClassification> timeline = new ArrayList<>(detections.frames());
        if (timeline.stream().anyMatch(java.util.Objects::isNull)) {
            throw new IOException("Screen-detection results contain an invalid frame");
        }
        timeline.sort(java.util.Comparator.comparingDouble(ScreenFrameClassification::timestampSeconds));
        List<TimeRange> ranges = new ArrayList<>();
        double previousTimestamp = -1;
        for (int index = 0; index < timeline.size(); index++) {
            ScreenFrameClassification frame = timeline.get(index);
            if (frame.classification() == null
                    || !Double.isFinite(frame.timestampSeconds())
                    || frame.timestampSeconds() < 0
                    || frame.timestampSeconds() <= previousTimestamp) {
                throw new IOException("Screen-detection results contain an invalid frame");
            }
            previousTimestamp = frame.timestampSeconds();
            if ((frame.classification() == ScreenFrameClassification.Classification.OTHER_SCREEN
                    || frame.classification() == ScreenFrameClassification.Classification.UNCERTAIN)
                    && frame.timestampSeconds() < recordingDuration) {
                double intervalEnd = index + 1 < timeline.size()
                        ? timeline.get(index + 1).timestampSeconds()
                        : frame.timestampSeconds() + sampleIntervalSeconds;
                double end = Math.min(
                        recordingDuration,
                        Math.min(frame.timestampSeconds() + sampleIntervalSeconds, intervalEnd));
                ranges.add(new TimeRange(frame.timestampSeconds(), end));
            }
        }
        ranges.sort(java.util.Comparator.comparingDouble(TimeRange::startSeconds));
        return ranges;
    }

    private List<TimeRange> subtractExcludedRanges(
            TimeRange gameplayRange, List<TimeRange> otherScreenRanges) {
        List<TimeRange> remaining = new ArrayList<>();
        double cursor = gameplayRange.startSeconds();
        for (TimeRange otherScreen : otherScreenRanges) {
            if (otherScreen.endSeconds() <= cursor) {
                continue;
            }
            if (otherScreen.startSeconds() >= gameplayRange.endSeconds()) {
                break;
            }
            if (otherScreen.startSeconds() > cursor) {
                remaining.add(new TimeRange(cursor,
                        Math.min(otherScreen.startSeconds(), gameplayRange.endSeconds())));
            }
            cursor = Math.max(cursor, otherScreen.endSeconds());
            if (cursor >= gameplayRange.endSeconds()) {
                break;
            }
        }
        if (cursor < gameplayRange.endSeconds()) {
            remaining.add(new TimeRange(cursor, gameplayRange.endSeconds()));
        }
        return remaining.stream()
                .filter(range -> range.endSeconds() > range.startSeconds())
                .toList();
    }

    private VideoTrimmingResult saveEmptyResult(
            Path outputDirectory,
            Path outputVideo,
            String jobId,
            String status,
            int segmentCount) throws IOException {
        Files.deleteIfExists(outputVideo);
        VideoTrimmingResult result = new VideoTrimmingResult(jobId, status, null, 0, segmentCount);
        saveManifest(outputDirectory, result);
        log.info("No cleaned video generated for job {}: {}", jobId, status);
        return result;
    }

    private void destroyAndWait(Process process) {
        process.destroyForcibly();
        boolean interrupted = false;
        while (process.isAlive()) {
            try {
                process.waitFor();
            } catch (InterruptedException exception) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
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

    private void moveVideo(Path temporaryVideo, Path target) throws IOException {
        try {
            Files.move(temporaryVideo, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(temporaryVideo, target, StandardCopyOption.REPLACE_EXISTING);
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
            throw new IllegalArgumentException("Trimming ffmpeg timeout must be greater than zero");
        }
        if (!Double.isFinite(paddingBefore) || paddingBefore < 0
                || !Double.isFinite(paddingAfter) || paddingAfter < 0) {
            throw new IllegalArgumentException("Gameplay trimming padding must be finite and non-negative");
        }
        if (!Double.isFinite(sampleInterval) || sampleInterval <= 0) {
            throw new IllegalArgumentException("Screen sampling interval must be greater than zero");
        }
    }

    private record TimeRange(double startSeconds, double endSeconds) {
    }
}
