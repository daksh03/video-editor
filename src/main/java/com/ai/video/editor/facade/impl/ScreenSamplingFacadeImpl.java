package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.RecordingInfo;
import com.ai.video.editor.dto.ScreenSamplingResult;
import com.ai.video.editor.dto.VideoJobMetadata;
import com.ai.video.editor.facade.RecordingDiscoveryFacade;
import com.ai.video.editor.facade.ScreenSamplingFacade;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@Slf4j
public class ScreenSamplingFacadeImpl implements ScreenSamplingFacade {
    private static final String SAMPLE_FILE_PREFIX = "sample-";
    private static final Pattern SAMPLE_FILE_PATTERN = Pattern.compile("sample-(\\d+)\\.jpg");

    private final ObjectMapper objectMapper;
    private final RecordingDiscoveryFacade recordingDiscoveryFacade;
    private final Path recordingDirectory;
    private final Path jobsDirectory;
    private final String ffmpegPath;
    private final long ffmpegTimeoutMs;
    private final double sampleIntervalSeconds;
    private final int maxFrameWidth;

    public ScreenSamplingFacadeImpl(
            ObjectMapper objectMapper,
            RecordingDiscoveryFacade recordingDiscoveryFacade,
            @Value("${video.recording.path:recordings}") String recordingPath,
            @Value("${video.jobs.directory:jobs}") String jobsPath,
            @Value("${video.ffmpeg.path:ffmpeg}") String ffmpegPath,
            @Value("${video.ffmpeg.timeout-ms:120000}") long ffmpegTimeoutMs,
            @Value("${video.screen-sampling.interval-seconds:10}") double sampleIntervalSeconds,
            @Value("${video.screen-sampling.max-frame-width:480}") int maxFrameWidth) {
        if (ffmpegTimeoutMs <= 0) {
            throw new IllegalArgumentException("ffmpeg timeout must be greater than zero");
        }
        if (!Double.isFinite(sampleIntervalSeconds) || sampleIntervalSeconds <= 0) {
            throw new IllegalArgumentException("screen sampling interval must be finite and greater than zero");
        }
        if (maxFrameWidth <= 0) {
            throw new IllegalArgumentException("maximum screen sample width must be greater than zero");
        }
        this.objectMapper = objectMapper;
        this.recordingDiscoveryFacade = recordingDiscoveryFacade;
        this.recordingDirectory = Path.of(recordingPath).toAbsolutePath().normalize();
        this.jobsDirectory = Path.of(jobsPath).toAbsolutePath().normalize();
        this.ffmpegPath = ffmpegPath;
        this.ffmpegTimeoutMs = ffmpegTimeoutMs;
        this.sampleIntervalSeconds = sampleIntervalSeconds;
        this.maxFrameWidth = maxFrameWidth;
    }

    @Override
    public ScreenSamplingResult sampleScreens(String jobId) throws IOException {
        validateJobId(jobId);
        Path jobDirectory = resolveJobDirectory(jobId);
        VideoJobMetadata metadata = readJobMetadata(jobDirectory);
        Path recording = resolveRecording(metadata);
        double durationSeconds = readDuration(metadata);

        Path workingDirectory = createJobDirectory(jobDirectory, "working");
        Path samplesDirectory = createJobDirectory(workingDirectory, "screen-samples");
        createJobDirectory(jobDirectory, "output");

        Path stagingDirectory = Files.createTempDirectory(samplesDirectory, ".sampling-");
        try {
            runFfmpeg(recording, stagingDirectory);
            List<Path> samples = listSampleFiles(stagingDirectory);
            int expectedCount = (int) Math.ceil(durationSeconds / sampleIntervalSeconds);
            if (samples.size() != expectedCount || samples.isEmpty()) {
                throw new IOException("ffmpeg produced an unexpected number of screen samples");
            }

            List<ScreenSamplingResult.FrameSample> frames = new ArrayList<>(samples.size());
            for (int index = 0; index < samples.size(); index++) {
                Path source = samples.get(index);
                if (sampleIndex(source) != index) {
                    throw new IOException("ffmpeg produced a non-sequential screen sample sequence");
                }
                String fileName = source.getFileName().toString();
                double timestampSeconds = index * sampleIntervalSeconds;
                frames.add(new ScreenSamplingResult.FrameSample(fileName, timestampSeconds));
            }

            ScreenSamplingResult result = new ScreenSamplingResult(
                    "working/screen-samples",
                    sampleIntervalSeconds,
                    maxFrameWidth,
                    List.copyOf(frames));
            Path stagedManifest = stagingDirectory.resolve("manifest.json");
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(stagedManifest.toFile(), result);
            Files.deleteIfExists(samplesDirectory.resolve("manifest.json"));
            for (Path sample : samples) {
                moveFile(sample, samplesDirectory.resolve(sample.getFileName()));
            }
            moveFile(stagedManifest, samplesDirectory.resolve("manifest.json"));
            removeStaleSamples(samplesDirectory, frames);
            log.info("Generated {} screen samples for video job {}", frames.size(), jobId);
            return result;
        } finally {
            deleteStagingDirectory(stagingDirectory);
        }
    }

    private void runFfmpeg(Path recording, Path stagingDirectory) throws IOException {
        Path processOutput = stagingDirectory.resolve("ffmpeg.log");
        String outputPattern = stagingDirectory.resolve(SAMPLE_FILE_PREFIX + "%05d.jpg").toString();
        Process process = new ProcessBuilder(
                ffmpegPath,
                "-nostdin",
                "-hide_banner",
                "-loglevel", "error",
                "-y",
                "-i", recording.toString(),
                "-vf", "fps=" + (1.0 / sampleIntervalSeconds) + ":round=up"
                        + ",scale=w='min(" + maxFrameWidth + ",iw)':h=-2",
                "-an",
                "-sn",
                "-dn",
                "-q:v", "3",
                "-start_number", "0",
                outputPattern)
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

        if (process.exitValue() != 0) {
            String output = Files.readString(processOutput);
            log.warn("ffmpeg screen sampling failed: {}", output.trim());
            throw new IOException("ffmpeg could not sample the selected recording");
        }
    }

    private List<Path> listSampleFiles(Path directory) throws IOException {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory, "sample-*.jpg")) {
            List<Path> samples = new ArrayList<>();
            for (Path entry : entries) {
                if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) && Files.size(entry) > 0) {
                    samples.add(entry);
                }
            }
            samples.sort(Comparator.comparingLong(this::sampleIndex));
            return samples;
        }
    }

    private long sampleIndex(Path sample) {
        Matcher matcher = SAMPLE_FILE_PATTERN.matcher(sample.getFileName().toString());
        if (!matcher.matches()) {
            throw new IllegalArgumentException("Unexpected screen sample filename");
        }
        return Long.parseLong(matcher.group(1));
    }

    private void removeStaleSamples(
            Path samplesDirectory, List<ScreenSamplingResult.FrameSample> currentFrames) throws IOException {
        Set<String> currentNames = new HashSet<>(currentFrames.stream()
                .map(ScreenSamplingResult.FrameSample::fileName)
                .toList());
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(samplesDirectory, "sample-*.jpg")) {
            for (Path entry : entries) {
                if (!currentNames.contains(entry.getFileName().toString())) {
                    Files.deleteIfExists(entry);
                }
            }
        }
    }

    private void validateJobId(String jobId) {
        if (jobId == null || !jobId.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new IllegalArgumentException("A valid jobId is required");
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

    private double readDuration(VideoJobMetadata metadata) throws IOException {
        if (metadata.videoMetadata() == null) {
            throw new IOException("Stored video metadata was not found");
        }
        double duration = metadata.videoMetadata().getDurationSeconds();
        if (!Double.isFinite(duration) || duration <= 0
                || duration / sampleIntervalSeconds > Integer.MAX_VALUE) {
            throw new IOException("Stored video duration is invalid for sampling");
        }
        return duration;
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

    private void moveFile(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void deleteStagingDirectory(Path directory) throws IOException {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (Path entry : entries) {
                Files.deleteIfExists(entry);
            }
        }
        Files.deleteIfExists(directory);
    }
}
