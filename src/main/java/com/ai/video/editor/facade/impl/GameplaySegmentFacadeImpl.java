package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.GameplaySegment;
import com.ai.video.editor.dto.GameplaySegmentResult;
import com.ai.video.editor.dto.ScreenDetectionResult;
import com.ai.video.editor.dto.ScreenFrameClassification;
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
import java.util.Comparator;
import java.util.List;

@Service
@Slf4j
public class GameplaySegmentFacadeImpl implements GameplaySegmentFacade {
    private final ObjectMapper objectMapper;
    private final Path jobsDirectory;
    private final double sampleIntervalSeconds;
    private final double maximumGapSeconds;
    private final double minimumDurationSeconds;
    private final int minimumGameplayFrames;

    public GameplaySegmentFacadeImpl(
            ObjectMapper objectMapper,
            @Value("${video.jobs.directory:jobs}") String jobsPath,
            @Value("${video.screen-sampling.interval-seconds:10}") double sampleIntervalSeconds,
            @Value("${video.gameplay-segments.maximum-gap-seconds:30}") double maximumGapSeconds,
            @Value("${video.gameplay-segments.minimum-duration-seconds:30}") double minimumDurationSeconds,
            @Value("${video.gameplay-segments.minimum-gameplay-frames:3}") int minimumGameplayFrames) {
        validateConfiguration(
                sampleIntervalSeconds, maximumGapSeconds, minimumDurationSeconds, minimumGameplayFrames);
        this.objectMapper = objectMapper;
        this.jobsDirectory = Path.of(jobsPath).toAbsolutePath().normalize();
        this.sampleIntervalSeconds = sampleIntervalSeconds;
        this.maximumGapSeconds = maximumGapSeconds;
        this.minimumDurationSeconds = minimumDurationSeconds;
        this.minimumGameplayFrames = minimumGameplayFrames;
    }

    @Override
    public GameplaySegmentResult detectGameplaySegments(String jobId) throws IOException {
        validateJobId(jobId);
        Path jobDirectory = resolveJobDirectory(jobId);
        Path workingDirectory = resolveWorkingDirectory(jobDirectory);
        ScreenDetectionResult detections = readScreenDetection(workingDirectory);

        List<ScreenFrameClassification> timeline = detections.frames().stream()
                .peek(this::validateClassification)
                .sorted(Comparator.comparingDouble(ScreenFrameClassification::timestampSeconds)
                        .thenComparing(ScreenFrameClassification::fileName))
                .toList();
        List<Double> gameplayTimestamps = uniqueGameplayTimestamps(timeline);
        List<GameplaySegment> segments = buildSegments(timeline);
        int includedGameplayFrames = segments.stream()
                .mapToInt(GameplaySegment::detectedGameplayFrames)
                .sum();
        GameplaySegmentResult result = new GameplaySegmentResult(
                jobId,
                timeline.size(),
                gameplayTimestamps.size(),
                gameplayTimestamps.size() - includedGameplayFrames,
                List.copyOf(segments));

        saveResult(workingDirectory, result);
        log.info("Detected {} gameplay segments for job {} from {} gameplay classifications; "
                        + "ignored {} isolated/short detections",
                segments.size(), jobId, gameplayTimestamps.size(),
                gameplayTimestamps.size() - includedGameplayFrames);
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

    private List<GameplaySegment> buildSegments(List<ScreenFrameClassification> timeline) {
        List<GameplaySegment> segments = new ArrayList<>();
        Double start = null;
        double last = 0;
        int gameplayFrames = 0;
        for (ScreenFrameClassification frame : timeline) {
            double timestamp = frame.timestampSeconds();
            if (frame.classification() == ScreenFrameClassification.Classification.UNCERTAIN) {
                if (start != null) {
                    addIfMeaningful(segments, start, last, gameplayFrames, timestamp);
                    start = null;
                    gameplayFrames = 0;
                }
                continue;
            }
            if (frame.classification() != ScreenFrameClassification.Classification.CHESS_GAME) {
                continue;
            }
            if (start == null) {
                start = timestamp;
                last = timestamp;
                gameplayFrames = 1;
            } else if (timestamp - last <= maximumGapSeconds) {
                last = timestamp;
                gameplayFrames++;
            } else {
                addIfMeaningful(segments, start, last, gameplayFrames, Double.POSITIVE_INFINITY);
                start = timestamp;
                last = timestamp;
                gameplayFrames = 1;
            }
        }
        if (start != null) {
            addIfMeaningful(segments, start, last, gameplayFrames, Double.POSITIVE_INFINITY);
        }
        return segments;
    }

    private void addIfMeaningful(
            List<GameplaySegment> segments,
            double start,
            double last,
            int gameplayFrames,
            double endLimit) {
        double end = Math.min(last + sampleIntervalSeconds, endLimit);
        double duration = end - start;
        if (gameplayFrames < minimumGameplayFrames || duration < minimumDurationSeconds) {
            return;
        }
        segments.add(new GameplaySegment(
                segments.size() + 1,
                start,
                end,
                duration,
                gameplayFrames));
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

    private void validateConfiguration(
            double sampleInterval,
            double maximumGap,
            double minimumDuration,
            int minimumFrames) {
        if (!Double.isFinite(sampleInterval) || sampleInterval <= 0) {
            throw new IllegalArgumentException("Gameplay sample interval must be greater than zero");
        }
        if (!Double.isFinite(maximumGap) || maximumGap < sampleInterval) {
            throw new IllegalArgumentException("Gameplay maximum gap must be at least one sample interval");
        }
        if (!Double.isFinite(minimumDuration) || minimumDuration <= 0) {
            throw new IllegalArgumentException("Gameplay minimum duration must be greater than zero");
        }
        if (minimumFrames < 2) {
            throw new IllegalArgumentException("At least two gameplay frames are required per segment");
        }
    }
}
