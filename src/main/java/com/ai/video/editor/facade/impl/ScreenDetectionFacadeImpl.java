package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.ScreenDetectionResult;
import com.ai.video.editor.dto.ScreenFrameClassification;
import com.ai.video.editor.dto.ScreenFrameImage;
import com.ai.video.editor.dto.ScreenSamplingResult;
import com.ai.video.editor.dto.RecordingInfo;
import com.ai.video.editor.dto.VideoJobMetadata;
import com.ai.video.editor.facade.OllamaVisionFacade;
import com.ai.video.editor.facade.RecordingDiscoveryFacade;
import com.ai.video.editor.facade.ScreenDetectionFacade;
import com.ai.video.editor.service.OpenCvScreenClassifier;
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
import java.util.Locale;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

@Service
@Slf4j
public class ScreenDetectionFacadeImpl implements ScreenDetectionFacade {
    private final ObjectMapper objectMapper;
    private final OpenCvScreenClassifier openCvScreenClassifier;
    private final OllamaVisionFacade ollamaVisionFacade;
    private final RecordingDiscoveryFacade recordingDiscoveryFacade;
    private final Path jobsDirectory;
    private final Path recordingDirectory;
    private final String ffmpegPath;
    private final long ffmpegTimeoutMs;
    private final int batchSize;
    private final int maxFrameWidth;
    private final double initialSampleIntervalSeconds;
    private final double refinementIntervalSeconds;

    public ScreenDetectionFacadeImpl(
            ObjectMapper objectMapper,
            OpenCvScreenClassifier openCvScreenClassifier,
            OllamaVisionFacade ollamaVisionFacade,
            RecordingDiscoveryFacade recordingDiscoveryFacade,
            @Value("${video.jobs.directory:jobs}") String jobsPath,
            @Value("${video.recording.path:recordings}") String recordingPath,
            @Value("${video.ffmpeg.path:ffmpeg}") String ffmpegPath,
            @Value("${video.ffmpeg.timeout-ms:120000}") long ffmpegTimeoutMs,
            @Value("${video.ollama.batch-size:5}") int batchSize,
            @Value("${video.screen-sampling.max-frame-width:480}") int maxFrameWidth,
            @Value("${video.screen-sampling.interval-seconds:10}") double initialSampleIntervalSeconds,
            @Value("${video.screen-detection.refinement-interval-seconds:1}") double refinementIntervalSeconds) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("Ollama batch size must be greater than zero");
        }
        if (ffmpegTimeoutMs <= 0 || maxFrameWidth <= 0
                || !Double.isFinite(initialSampleIntervalSeconds) || initialSampleIntervalSeconds <= 0
                || !Double.isFinite(refinementIntervalSeconds) || refinementIntervalSeconds <= 0) {
            throw new IllegalArgumentException("Screen refinement configuration must be greater than zero");
        }
        this.objectMapper = objectMapper;
        this.openCvScreenClassifier = openCvScreenClassifier;
        this.ollamaVisionFacade = ollamaVisionFacade;
        this.recordingDiscoveryFacade = recordingDiscoveryFacade;
        this.jobsDirectory = Path.of(jobsPath).toAbsolutePath().normalize();
        this.recordingDirectory = Path.of(recordingPath).toAbsolutePath().normalize();
        this.ffmpegPath = ffmpegPath;
        this.ffmpegTimeoutMs = ffmpegTimeoutMs;
        this.batchSize = batchSize;
        this.maxFrameWidth = maxFrameWidth;
        this.initialSampleIntervalSeconds = initialSampleIntervalSeconds;
        this.refinementIntervalSeconds = refinementIntervalSeconds;
    }

    @Override
    public ScreenDetectionResult detectScreens(String jobId) throws IOException {
        validateJobId(jobId);
        Path jobDirectory = resolveJobDirectory(jobId);
        Path workingDirectory = resolveWorkingDirectory(jobDirectory);
        Path samplesDirectory = resolveSamplesDirectory(workingDirectory);
        List<ScreenSamplingResult.FrameSample> manifest = readManifest(samplesDirectory);
        if (manifest.isEmpty()) {
            throw new IOException("Screen-sampling manifest contains no frames");
        }

        List<ScreenFrameImage> initialFrames = new ArrayList<>(manifest.size());
        for (ScreenSamplingResult.FrameSample frame : manifest) {
            Path image = resolveSample(samplesDirectory, frame);
            initialFrames.add(new ScreenFrameImage(
                    frame.fileName(), frame.timestampSeconds(), Files.readAllBytes(image)));
        }

        List<ScreenFrameClassification> initialClassifications = classifyOpenCvFirst(initialFrames);
        VideoJobMetadata metadata = readJobMetadata(jobDirectory);
        double recordingDuration = readRecordingDuration(metadata);
        List<Double> refinementTimestamps = findRefinementTimestamps(
                initialClassifications,
                initialSampleIntervalSeconds,
                recordingDuration);

        List<ScreenFrameClassification> refinedClassifications = List.of();
        if (!refinementTimestamps.isEmpty()) {
            Path recording = resolveRecording(metadata);
            List<ScreenFrameImage> refinedFrames = extractRefinementFrames(
                    recording, samplesDirectory, refinementTimestamps);
            refinedClassifications = classifyOpenCvFirst(refinedFrames);
            logRefinementResults(jobId, refinedClassifications, refinementTimestamps.size());
        } else {
            log.info("No additional screen-refinement frames needed for video job {}", jobId);
        }
        List<ScreenFrameClassification> classifications =
                mergeClassifications(initialClassifications, refinedClassifications);

        long chessGameCount = count(classifications, ScreenFrameClassification.Classification.CHESS_GAME);
        long otherScreenCount = count(classifications, ScreenFrameClassification.Classification.OTHER_SCREEN);
        long uncertainCount = count(classifications, ScreenFrameClassification.Classification.UNCERTAIN);
        long openCvCount = countBySource(
                classifications, ScreenFrameClassification.DetectionSource.OPENCV);
        long ollamaCount = countBySource(
                classifications, ScreenFrameClassification.DetectionSource.OLLAMA);
        ScreenDetectionResult result = new ScreenDetectionResult(
                jobId,
                classifications.size(),
                Math.toIntExact(chessGameCount),
                Math.toIntExact(otherScreenCount),
                Math.toIntExact(uncertainCount),
                Math.toIntExact(openCvCount),
                Math.toIntExact(ollamaCount),
                List.copyOf(classifications));

        Path resultsFile = workingDirectory.resolve("screen-detection.json");
        Path temporaryFile = Files.createTempFile(workingDirectory, ".screen-detection-", ".json");
        try {
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(temporaryFile.toFile(), result);
            try {
                Files.move(temporaryFile, resultsFile,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException exception) {
                Files.move(temporaryFile, resultsFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporaryFile);
        }

        log.info("Classified {} sampled frames for video job {}: {} by OpenCV, {} by Ollama; "
                        + "{} chess, {} other, {} uncertain",
                classifications.size(), jobId, openCvCount, ollamaCount,
                chessGameCount, otherScreenCount, uncertainCount);
        return result;
    }

    private List<ScreenFrameClassification> classifyOpenCvFirst(List<ScreenFrameImage> frames)
            throws IOException {
        List<ScreenFrameClassification> classifications = new ArrayList<>(frames.size());
        List<ScreenFrameImage> uncertainFrames = new ArrayList<>();
        for (ScreenFrameImage frame : frames) {
            ScreenFrameClassification openCvResult = openCvScreenClassifier.classify(frame);
            if (openCvResult.classification() == ScreenFrameClassification.Classification.UNCERTAIN) {
                uncertainFrames.add(frame);
            } else {
                classifications.add(openCvResult);
            }
        }
        for (int from = 0; from < uncertainFrames.size(); from += batchSize) {
            int to = Math.min(from + batchSize, uncertainFrames.size());
            classifications.addAll(classifyOllamaBatch(uncertainFrames.subList(from, to)));
        }
        return classifications.stream()
                .sorted(Comparator.comparingDouble(ScreenFrameClassification::timestampSeconds)
                        .thenComparing(ScreenFrameClassification::fileName))
                .toList();
    }

    private List<Double> findRefinementTimestamps(
            List<ScreenFrameClassification> timeline,
            double initialIntervalSeconds,
            double recordingDuration) {
        TreeSet<Double> timestamps = new TreeSet<>();
        TreeSet<Long> originalTimestampMicros = new TreeSet<>();
        for (ScreenFrameClassification frame : timeline) {
            originalTimestampMicros.add(Math.round(frame.timestampSeconds() * 1_000_000));
        }

        // 1. Refine around UNCERTAIN frames
        for (ScreenFrameClassification frame : timeline) {
            if (frame.classification() == ScreenFrameClassification.Classification.UNCERTAIN) {
                double radius = initialIntervalSeconds / 2;
                addRefinementRange(
                        timestamps,
                        Math.max(0, frame.timestampSeconds() - radius),
                        Math.min(recordingDuration, frame.timestampSeconds() + radius),
                        recordingDuration);
            }
        }

        // 2. Refine around direct transitions between CHESS_GAME and OTHER_SCREEN
        for (int index = 1; index < timeline.size(); index++) {
            ScreenFrameClassification previous = timeline.get(index - 1);
            ScreenFrameClassification current = timeline.get(index);
            if (isChessOtherTransition(previous.classification(), current.classification())) {
                addRefinementRange(
                        timestamps,
                        previous.timestampSeconds(),
                        current.timestampSeconds(),
                        recordingDuration);
            }
        }

        // 3. Probe inside long continuous CHESS_GAME regions to catch false-positive stretches
        double probeIntervalSeconds = Math.max(initialIntervalSeconds * 3.0, 30.0);
        int runStartIndex = -1;
        for (int index = 0; index <= timeline.size(); index++) {
            boolean isChess = index < timeline.size()
                    && timeline.get(index).classification() == ScreenFrameClassification.Classification.CHESS_GAME;
            if (isChess && runStartIndex == -1) {
                runStartIndex = index;
            } else if (!isChess && runStartIndex != -1) {
                double runStart = timeline.get(runStartIndex).timestampSeconds();
                double runEnd = timeline.get(index - 1).timestampSeconds();
                if (runEnd - runStart >= probeIntervalSeconds) {
                    for (double t = runStart + probeIntervalSeconds / 2.0;
                         t < runEnd;
                         t += probeIntervalSeconds) {
                        double snapped = Math.round(t / refinementIntervalSeconds) * refinementIntervalSeconds;
                        if (snapped > runStart && snapped < runEnd && snapped < recordingDuration) {
                            timestamps.add(snapped);
                        }
                    }
                }
                runStartIndex = -1;
            }
        }

        timestamps.removeIf(timestamp ->
                originalTimestampMicros.contains(Math.round(timestamp * 1_000_000)));
        return List.copyOf(timestamps);
    }

    private void addRefinementRange(
            TreeSet<Double> timestamps, double start, double end, double recordingDuration) {
        long firstIndex = Math.max(0, (long) Math.ceil(start / refinementIntervalSeconds - 1e-9));
        long lastIndex = (long) Math.floor(end / refinementIntervalSeconds + 1e-9);
        for (long index = firstIndex; index <= lastIndex; index++) {
            double timestamp = index * refinementIntervalSeconds;
            if (timestamp < recordingDuration) {
                timestamps.add(timestamp);
            }
        }
    }

    private boolean isChessOtherTransition(
            ScreenFrameClassification.Classification previous,
            ScreenFrameClassification.Classification current) {
        return previous == ScreenFrameClassification.Classification.CHESS_GAME
                && current == ScreenFrameClassification.Classification.OTHER_SCREEN
                || previous == ScreenFrameClassification.Classification.OTHER_SCREEN
                && current == ScreenFrameClassification.Classification.CHESS_GAME;
    }

    private List<ScreenFrameImage> extractRefinementFrames(
            Path recording, Path samplesDirectory, List<Double> timestamps) throws IOException {
        List<ScreenFrameImage> frames = new ArrayList<>(timestamps.size());
        for (double timestamp : timestamps) {
            String fileName = String.format(Locale.ROOT, "refined-%012d.jpg",
                    Math.round(timestamp * 1_000_000));
            Path target = samplesDirectory.resolve(fileName);
            if (Files.isSymbolicLink(target)
                    || Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Refined sample path is not a regular file: " + fileName);
            }
            extractFrame(recording, timestamp, target);
            frames.add(new ScreenFrameImage(fileName, timestamp, Files.readAllBytes(target)));
        }
        return frames;
    }

    private void extractFrame(Path recording, double timestamp, Path target) throws IOException {
        Path temporaryFrame = Files.createTempFile(target.getParent(), ".refined-", ".jpg");
        Path processOutput = Files.createTempFile(target.getParent(), ".refinement-ffmpeg-", ".log");
        try {
            Process process = new ProcessBuilder(
                    ffmpegPath,
                    "-nostdin",
                    "-hide_banner",
                    "-loglevel", "error",
                    "-y",
                    "-ss", Double.toString(timestamp),
                    "-i", recording.toString(),
                    "-frames:v", "1",
                    "-vf", "scale=w='min(" + maxFrameWidth + ",iw)':h=-2",
                    "-an",
                    "-sn",
                    "-dn",
                    "-q:v", "3",
                    temporaryFrame.toString())
                    .redirectErrorStream(true)
                    .redirectOutput(processOutput.toFile())
                    .start();
            try {
                if (!process.waitFor(ffmpegTimeoutMs, TimeUnit.MILLISECONDS)) {
                    destroyAndWait(process);
                    throw new IOException("ffmpeg refinement timed out after " + ffmpegTimeoutMs + " ms");
                }
            } catch (InterruptedException exception) {
                destroyAndWait(process);
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while extracting a refined screen sample", exception);
            }

            if (process.exitValue() != 0 || Files.size(temporaryFrame) == 0) {
                String output = Files.readString(processOutput);
                log.warn("ffmpeg failed to refine screen sample at {} seconds: {}", timestamp, output.trim());
                throw new IOException("ffmpeg could not extract refined screen sample at " + timestamp + " seconds");
            }
            moveRefinedFrame(temporaryFrame, target);
        } finally {
            Files.deleteIfExists(temporaryFrame);
            Files.deleteIfExists(processOutput);
        }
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

    private void moveRefinedFrame(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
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
                || fileName.indexOf('\0') >= 0
                || associatedRecording.getFilePath() == null) {
            throw new IOException("Job metadata does not contain a valid recording association");
        }
        RecordingInfo availableRecording = recordingDiscoveryFacade.discoverRecordings().stream()
                .filter(item -> fileName.equals(item.getFileName()))
                .findFirst()
                .orElseThrow(() -> new IOException("Associated recording is no longer available"));
        Path realDirectory = recordingDirectory.toRealPath();
        Path realRecording = Path.of(availableRecording.getFilePath()).toRealPath();
        Path associatedPath = Path.of(associatedRecording.getFilePath()).toAbsolutePath().normalize();
        if (!realRecording.startsWith(realDirectory)
                || !Files.isRegularFile(realRecording, LinkOption.NOFOLLOW_LINKS)
                || !realRecording.equals(associatedPath)
                || availableRecording.getFileSize() != associatedRecording.getFileSize()
                || availableRecording.getLastModified() != associatedRecording.getLastModified()) {
            throw new IOException("The job's associated recording is no longer valid");
        }
        return realRecording;
    }

    private double readRecordingDuration(VideoJobMetadata metadata) throws IOException {
        double duration = metadata.videoMetadata().getDurationSeconds();
        if (!Double.isFinite(duration) || duration <= 0) {
            throw new IOException("Stored video duration is invalid for screen refinement");
        }
        return duration;
    }

    private void logRefinementResults(
            String jobId, List<ScreenFrameClassification> classifications, int sampledFrameCount) {
        long chessCount = count(classifications, ScreenFrameClassification.Classification.CHESS_GAME);
        long otherCount = count(classifications, ScreenFrameClassification.Classification.OTHER_SCREEN);
        long uncertainCount = count(classifications, ScreenFrameClassification.Classification.UNCERTAIN);
        log.info("Screen refinement sampled {} additional frames for job {}: {} chess, {} other, {} uncertain",
                sampledFrameCount, jobId, chessCount, otherCount, uncertainCount);
    }

    private List<ScreenFrameClassification> mergeClassifications(
            List<ScreenFrameClassification> initial, List<ScreenFrameClassification> refined) {
        TreeMap<Double, ScreenFrameClassification> timeline = new TreeMap<>();
        for (ScreenFrameClassification classification : initial) {
            timeline.putIfAbsent(classification.timestampSeconds(), classification);
        }
        for (ScreenFrameClassification classification : refined) {
            timeline.put(classification.timestampSeconds(), classification);
        }
        log.debug("Merged {} initial and {} refined classifications into {} unique timestamps",
                initial.size(), refined.size(), timeline.size());
        return List.copyOf(timeline.values());
    }

    private List<ScreenFrameClassification> classifyOllamaBatch(List<ScreenFrameImage> batch) {
        List<ScreenFrameClassification> results = null;
        try {
            results = ollamaVisionFacade.classifyFrames(batch);
        } catch (IOException | RuntimeException exception) {
            log.warn("Ollama classification batch failed for frames {}; retrying individually",
                    batch.stream().map(ScreenFrameImage::fileName).toList(), exception);
        }

        List<ScreenFrameClassification> validResults = orderValidResults(batch, results);
        if (validResults != null) {
            return validResults;
        }
        log.warn("Ollama returned an incomplete or invalid batch for frames {}; retrying individually",
                batch.stream().map(ScreenFrameImage::fileName).toList());

        List<ScreenFrameClassification> individualResults = new ArrayList<>(batch.size());
        for (ScreenFrameImage frame : batch) {
            try {
                List<ScreenFrameClassification> individual =
                        ollamaVisionFacade.classifyFrames(List.of(frame));
                List<ScreenFrameClassification> validIndividual =
                        orderValidResults(List.of(frame), individual);
                if (validIndividual != null) {
                    individualResults.add(validIndividual.getFirst());
                } else {
                    log.warn("Ollama returned an incomplete or invalid classification for frame {}",
                            frame.fileName());
                    individualResults.add(uncertainClassification(frame));
                }
            } catch (IOException | RuntimeException exception) {
                log.warn("Ollama classification failed for frame {}", frame.fileName(), exception);
                individualResults.add(uncertainClassification(frame));
            }
        }
        return List.copyOf(individualResults);
    }

    private List<ScreenFrameClassification> orderValidResults(
            List<ScreenFrameImage> frames, List<ScreenFrameClassification> results) {
        if (results == null || results.size() != frames.size()) {
            return null;
        }
        java.util.Map<String, ScreenFrameImage> expectedFrames = new java.util.HashMap<>();
        for (ScreenFrameImage frame : frames) {
            if (expectedFrames.putIfAbsent(frame.fileName(), frame) != null) {
                return null;
            }
        }
        java.util.Map<String, ScreenFrameClassification> resultsByFileName = new java.util.HashMap<>();
        for (ScreenFrameClassification result : results) {
            if (result == null
                    || result.classification() == null
                    || result.detectionSource() != ScreenFrameClassification.DetectionSource.OLLAMA) {
                return null;
            }
            ScreenFrameImage expectedFrame = expectedFrames.get(result.fileName());
            if (expectedFrame == null
                    || Double.compare(expectedFrame.timestampSeconds(), result.timestampSeconds()) != 0
                    || resultsByFileName.putIfAbsent(result.fileName(), result) != null) {
                return null;
            }
        }
        if (resultsByFileName.size() != frames.size()) {
            return null;
        }
        return frames.stream().map(frame -> resultsByFileName.get(frame.fileName())).toList();
    }

    private ScreenFrameClassification uncertainClassification(ScreenFrameImage frame) {
        return new ScreenFrameClassification(
                frame.fileName(),
                frame.timestampSeconds(),
                ScreenFrameClassification.Classification.UNCERTAIN,
                "Ollama could not produce a valid classification",
                null,
                ScreenFrameClassification.DetectionSource.OLLAMA);
    }

    private long count(
            List<ScreenFrameClassification> classifications,
            ScreenFrameClassification.Classification classification) {
        return classifications.stream().filter(frame -> frame.classification() == classification).count();
    }

    private long countBySource(
            List<ScreenFrameClassification> classifications,
            ScreenFrameClassification.DetectionSource source) {
        return classifications.stream()
                .filter(frame -> Objects.equals(frame.detectionSource(), source))
                .count();
    }

    private void validateJobId(String jobId) {
        if (jobId == null || !jobId.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new IllegalArgumentException("A valid jobId is required");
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

    private Path resolveSamplesDirectory(Path workingDirectory) throws IOException {
        Path samplesDirectory = workingDirectory.resolve("screen-samples");
        if (!Files.isDirectory(samplesDirectory, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(samplesDirectory)) {
            throw new IOException("Screen-sampling directory was not found");
        }
        Path realSamplesDirectory = samplesDirectory.toRealPath();
        if (!realSamplesDirectory.startsWith(workingDirectory)) {
            throw new IOException("Screen-sampling directory is outside the job working directory");
        }
        return realSamplesDirectory;
    }

    private List<ScreenSamplingResult.FrameSample> readManifest(Path samplesDirectory) throws IOException {
        Path manifestPath = samplesDirectory.resolve("manifest.json");
        if (!Files.isRegularFile(manifestPath, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(manifestPath)) {
            throw new IOException("Screen-sampling manifest was not found");
        }
        Path realManifest = manifestPath.toRealPath();
        if (!realManifest.startsWith(samplesDirectory)) {
            throw new IOException("Screen-sampling manifest is outside its directory");
        }
        ScreenSamplingResult manifest =
                objectMapper.readValue(realManifest.toFile(), ScreenSamplingResult.class);
        if (manifest == null || manifest.frames() == null) {
            throw new IOException("Screen-sampling manifest is invalid");
        }
        return manifest.frames();
    }

    private Path resolveSample(Path samplesDirectory, ScreenSamplingResult.FrameSample frame) throws IOException {
        String fileName = frame.fileName();
        if (fileName == null || !fileName.matches("sample-\\d+\\.jpg")
                || frame.timestampSeconds() < 0 || !Double.isFinite(frame.timestampSeconds())) {
            throw new IOException("Screen-sampling manifest contains an invalid frame entry");
        }
        Path image = samplesDirectory.resolve(fileName).normalize();
        if (!image.startsWith(samplesDirectory)
                || !Files.isRegularFile(image, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(image)) {
            throw new IOException("Sample frame is missing or invalid: " + fileName);
        }
        Path realImage = image.toRealPath();
        if (!realImage.startsWith(samplesDirectory)) {
            throw new IOException("Sample frame is outside the screen-sampling directory");
        }
        return realImage;
    }
}
