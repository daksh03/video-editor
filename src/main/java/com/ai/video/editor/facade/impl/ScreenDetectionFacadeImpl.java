package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.ScreenDetectionResult;
import com.ai.video.editor.dto.ScreenFrameClassification;
import com.ai.video.editor.dto.ScreenFrameImage;
import com.ai.video.editor.dto.ScreenSamplingResult;
import com.ai.video.editor.facade.OllamaVisionFacade;
import com.ai.video.editor.facade.ScreenDetectionFacade;
import com.ai.video.editor.service.OpenCvScreenClassifier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

@Service
@Slf4j
public class ScreenDetectionFacadeImpl implements ScreenDetectionFacade {
    private final ObjectMapper objectMapper;
    private final OpenCvScreenClassifier openCvScreenClassifier;
    private final OllamaVisionFacade ollamaVisionFacade;
    private final Path jobsDirectory;
    private final int batchSize;

    public ScreenDetectionFacadeImpl(
            ObjectMapper objectMapper,
            OpenCvScreenClassifier openCvScreenClassifier,
            OllamaVisionFacade ollamaVisionFacade,
            @Value("${video.jobs.directory:jobs}") String jobsPath,
            @Value("${video.ollama.batch-size:5}") int batchSize) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("Ollama batch size must be greater than zero");
        }
        this.objectMapper = objectMapper;
        this.openCvScreenClassifier = openCvScreenClassifier;
        this.ollamaVisionFacade = ollamaVisionFacade;
        this.jobsDirectory = Path.of(jobsPath).toAbsolutePath().normalize();
        this.batchSize = batchSize;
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

        List<ScreenFrameClassification> classifications = new ArrayList<>(manifest.size());
        List<ScreenFrameImage> uncertainFrames = new ArrayList<>();
        for (ScreenSamplingResult.FrameSample frame : manifest) {
            Path image = resolveSample(samplesDirectory, frame);
            ScreenFrameImage frameImage = new ScreenFrameImage(
                    frame.fileName(), frame.timestampSeconds(), Files.readAllBytes(image));
            ScreenFrameClassification openCvResult = openCvScreenClassifier.classify(frameImage);
            if (openCvResult.classification() == ScreenFrameClassification.Classification.UNCERTAIN) {
                uncertainFrames.add(frameImage);
            } else {
                classifications.add(openCvResult);
            }
        }

        for (int from = 0; from < uncertainFrames.size(); from += batchSize) {
            int to = Math.min(from + batchSize, uncertainFrames.size());
            List<ScreenFrameImage> batch = uncertainFrames.subList(from, to);
            classifications.addAll(classifyOllamaBatch(batch));
        }
        classifications.sort(Comparator.comparingDouble(ScreenFrameClassification::timestampSeconds)
                .thenComparing(ScreenFrameClassification::fileName));
        if (classifications.size() != manifest.size()) {
            throw new IOException("Screen detection did not produce exactly one result per sampled frame");
        }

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
