package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.ScreenDetectionResult;
import com.ai.video.editor.dto.ScreenFrameClassification;
import com.ai.video.editor.dto.ScreenFrameImage;
import com.ai.video.editor.dto.ScreenSamplingResult;
import com.ai.video.editor.facade.OllamaVisionFacade;
import com.ai.video.editor.facade.ScreenDetectionFacade;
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
import java.util.List;
import java.util.Set;

@Service
@Slf4j
public class ScreenDetectionFacadeImpl implements ScreenDetectionFacade {
    private static final Set<String> ALLOWED_SAMPLE_NAMES =
            Set.of("sample-%05d.jpg", "sample-%d.jpg");

    private final ObjectMapper objectMapper;
    private final OllamaVisionFacade ollamaVisionFacade;
    private final Path jobsDirectory;
    private final int batchSize;

    public ScreenDetectionFacadeImpl(
            ObjectMapper objectMapper,
            OllamaVisionFacade ollamaVisionFacade,
            @Value("${video.jobs.directory:jobs}") String jobsPath,
            @Value("${video.ollama.batch-size:5}") int batchSize) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("Ollama batch size must be greater than zero");
        }
        this.objectMapper = objectMapper;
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
        for (int from = 0; from < manifest.size(); from += batchSize) {
            int to = Math.min(from + batchSize, manifest.size());
            List<ScreenFrameImage> batch = new ArrayList<>(to - from);
            for (ScreenSamplingResult.FrameSample frame : manifest.subList(from, to)) {
                Path image = resolveSample(samplesDirectory, frame);
                batch.add(new ScreenFrameImage(
                        frame.fileName(), frame.timestampSeconds(), Files.readAllBytes(image)));
            }
            List<ScreenFrameClassification> batchResults = ollamaVisionFacade.classifyFrames(batch);
            if (batchResults == null || batchResults.size() != batch.size()) {
                throw new IOException("Ollama returned an incomplete classification batch");
            }
            classifications.addAll(batchResults);
        }

        long chessGameCount = count(classifications, ScreenFrameClassification.Classification.CHESS_GAME);
        long otherScreenCount = count(classifications, ScreenFrameClassification.Classification.OTHER_SCREEN);
        long uncertainCount = count(classifications, ScreenFrameClassification.Classification.UNCERTAIN);
        ScreenDetectionResult result = new ScreenDetectionResult(
                jobId,
                classifications.size(),
                Math.toIntExact(chessGameCount),
                Math.toIntExact(otherScreenCount),
                Math.toIntExact(uncertainCount),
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

        log.info("Classified {} sampled frames for video job {}: {} chess, {} other, {} uncertain",
                classifications.size(), jobId, chessGameCount, otherScreenCount, uncertainCount);
        return result;
    }

    private long count(
            List<ScreenFrameClassification> classifications,
            ScreenFrameClassification.Classification classification) {
        return classifications.stream().filter(frame -> frame.classification() == classification).count();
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
