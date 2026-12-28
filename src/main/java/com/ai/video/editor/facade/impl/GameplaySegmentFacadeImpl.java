package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.GameplaySegment;
import com.ai.video.editor.dto.GameplaySegmentResult;
import com.ai.video.editor.dto.ScreenDetectionResult;
import com.ai.video.editor.dto.ScreenFrameClassification;
import com.ai.video.editor.dto.VideoJobMetadata;
import com.ai.video.editor.facade.GameplaySegmentFacade;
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

@Service
@Slf4j
public class GameplaySegmentFacadeImpl implements GameplaySegmentFacade {
    private final ObjectMapper objectMapper;
    private final Path jobsDirectory;
    private final double sampleIntervalSeconds;

    public GameplaySegmentFacadeImpl(
            ObjectMapper objectMapper,
            @Value("${video.jobs.directory:jobs}") String jobsPath,
            @Value("${video.screen-sampling.interval-seconds:10}") double sampleIntervalSeconds) {
        if (!Double.isFinite(sampleIntervalSeconds) || sampleIntervalSeconds <= 0) {
            throw new IllegalArgumentException("Gameplay sample interval must be greater than zero");
        }
        this.objectMapper = objectMapper;
        this.jobsDirectory = Path.of(jobsPath).toAbsolutePath().normalize();
        this.sampleIntervalSeconds = sampleIntervalSeconds;
    }

    @Override
    public GameplaySegmentResult detectGameplaySegments(String jobId) throws IOException {
        validateJobId(jobId);
        Path jobDirectory = resolveJobDirectory(jobId);
        Path workingDirectory = resolveWorkingDirectory(jobDirectory);
        ScreenDetectionResult detections = readScreenDetection(workingDirectory);
        double recordingDuration = readRecordingDuration(jobDirectory);

        List<ScreenFrameClassification> timeline = detections.frames().stream()
                .peek(this::validateClassification)
                .sorted(java.util.Comparator.comparingDouble(ScreenFrameClassification::timestampSeconds))
                .toList();
        validateTimeline(timeline, recordingDuration);
        List<Double> gameplayTimestamps = uniqueGameplayTimestamps(timeline);
        List<GameplaySegment> segments = buildSegments(timeline, recordingDuration);
        int includedGameplayFrames = segments.stream()
                .mapToInt(GameplaySegment::detectedGameplayFrames)
                .sum();
        GameplaySegmentResult result = new GameplaySegmentResult(
                jobId,
                timeline.size(),
                gameplayTimestamps.size(),
                0,
                List.copyOf(segments));

        saveResult(workingDirectory, result);
        log.info("Detected {} gameplay segments for job {} from {} gameplay classifications; "
                        + "ignored {} gameplay classifications",
                segments.size(), jobId, gameplayTimestamps.size(), 0);
        return result;
    }

    private List<Double> uniqueGameplayTimestamps(List<ScreenFrameClassification> timeline) {
        List<Double> timestamps = new ArrayList<>();
        Double previousTimestamp = null;
        for (ScreenFrameClassification frame : timeline) {
            if (frame.classification() != ScreenFrameClassification.Classification.CHESS_GAME) {
                continue;
            }
            double timestamp = frame.timestampSeconds();
            if (previousTimestamp == null || Double.compare(timestamp, previousTimestamp) != 0) {
                timestamps.add(timestamp);
                previousTimestamp = timestamp;
            }
        }
        return timestamps;
    }

    private List<GameplaySegment> buildSegments(
            List<ScreenFrameClassification> timeline, double recordingDuration) {
        List<GameplaySegment> segments = new ArrayList<>();
        double start = -1;
        double end = -1;
        int gameplayFrames = 0;
        for (int index = 0; index < timeline.size(); index++) {
            ScreenFrameClassification frame = timeline.get(index);
            double timestamp = frame.timestampSeconds();
            if (frame.classification() != ScreenFrameClassification.Classification.CHESS_GAME
                    || timestamp >= recordingDuration) {
                continue;
            }

            double intervalEnd = Math.min(recordingDuration, timestamp + sampleIntervalSeconds);
            if (index + 1 < timeline.size()) {
                intervalEnd = Math.min(intervalEnd, timeline.get(index + 1).timestampSeconds());
            }
            if (intervalEnd <= timestamp) {
                continue;
            }
            if (start >= 0 && Math.abs(end - timestamp) < 0.000001) {
                end = intervalEnd;
                gameplayFrames++;
            } else {
                addSegment(segments, start, end, gameplayFrames);
                start = timestamp;
                end = intervalEnd;
                gameplayFrames = 1;
            }
        }
        addSegment(segments, start, end, gameplayFrames);
        return segments;
    }

    private void addSegment(List<GameplaySegment> segments, double start, double end, int gameplayFrames) {
        if (start < 0 || end <= start || gameplayFrames == 0) {
            return;
        }
        double duration = end - start;
        segments.add(new GameplaySegment(
                segments.size() + 1,
                start,
                end,
                duration,
                gameplayFrames));
    }

    private void validateTimeline(List<ScreenFrameClassification> timeline, double recordingDuration) {
        double previousTimestamp = -1;
        for (ScreenFrameClassification frame : timeline) {
            if (frame.timestampSeconds() <= previousTimestamp || frame.timestampSeconds() >= recordingDuration) {
                throw new IllegalArgumentException("Screen-detection timeline contains duplicate or out-of-range times");
            }
            previousTimestamp = frame.timestampSeconds();
        }
    }

    private double readRecordingDuration(Path jobDirectory) throws IOException {
        Path metadataFile = jobDirectory.resolve("metadata.json");
        if (!Files.isRegularFile(metadataFile, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(metadataFile)) {
            throw new IOException("Video job metadata was not found");
        }
        VideoJobMetadata metadata = objectMapper.readValue(metadataFile.toFile(), VideoJobMetadata.class);
        if (metadata == null || metadata.videoMetadata() == null
                || !Double.isFinite(metadata.videoMetadata().getDurationSeconds())
                || metadata.videoMetadata().getDurationSeconds() <= 0) {
            throw new IOException("Video job metadata does not contain a valid recording duration");
        }
        return metadata.videoMetadata().getDurationSeconds();
    }

    private void validateClassification(ScreenFrameClassification frame) {
        if (frame == null || frame.classification() == null
                || !Double.isFinite(frame.timestampSeconds()) || frame.timestampSeconds() < 0) {
            throw new IllegalArgumentException("Screen-detection timeline contains an invalid classification");
        }
    }

    private ScreenDetectionResult readScreenDetection(Path workingDirectory) throws IOException {
        Path resultFile = workingDirectory.resolve("screen-detection.json");
        if (!Files.isRegularFile(resultFile, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(resultFile)) {
            throw new IOException("Screen-detection results were not found for this video job");
        }
        Path realResultFile = resultFile.toRealPath();
        if (!realResultFile.startsWith(workingDirectory)) {
            throw new IOException("Screen-detection results are outside the job working directory");
        }
        ScreenDetectionResult result =
                objectMapper.readValue(realResultFile.toFile(), ScreenDetectionResult.class);
        if (result == null || result.frames() == null) {
            throw new IOException("Screen-detection results are invalid");
        }
        return result;
    }

    private void saveResult(Path workingDirectory, GameplaySegmentResult result) throws IOException {
        Path resultFile = workingDirectory.resolve("gameplay-segments.json");
        Path temporaryFile = Files.createTempFile(workingDirectory, ".gameplay-segments-", ".json");
        try {
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(temporaryFile.toFile(), result);
            try {
                Files.move(temporaryFile, resultFile,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporaryFile, resultFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporaryFile);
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

}
