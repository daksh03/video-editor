package com.ai.video.editor.service;

import com.ai.video.editor.dto.VideoMetadata;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * Inspects recordings with ffprobe and maps its stream data to {@link VideoMetadata}.
 */
@Service
@Slf4j
public class VideoInspectionService {
    private final ObjectMapper objectMapper;
    private final Path recordingDirectory;
    private final String ffprobePath;
    private final long ffprobeTimeoutMs;

    @Autowired
    public VideoInspectionService(
            ObjectMapper objectMapper,
            @Value("${video.recording.path:recordings}") String recordingPath,
            @Value("${video.ffprobe.path:ffprobe}") String ffprobePath,
            @Value("${video.ffprobe.timeout-ms:120000}") long ffprobeTimeoutMs) {
        if (ffprobeTimeoutMs <= 0) {
            throw new IllegalArgumentException("ffprobe timeout must be greater than zero");
        }
        this.objectMapper = objectMapper;
        this.recordingDirectory = Path.of(recordingPath).toAbsolutePath().normalize();
        this.ffprobePath = ffprobePath;
        this.ffprobeTimeoutMs = ffprobeTimeoutMs;
    }

    public VideoInspectionService(ObjectMapper objectMapper, String recordingPath, String ffprobePath) {
        this(objectMapper, recordingPath, ffprobePath, 120_000);
    }

    /**
     * Inspects a recording located under the configured recording directory.
     *
     * @param recordingFileName recording filename or path relative to the recording directory
     * @return metadata extracted from the video's streams and format
     * @throws IOException if the recording is unavailable or ffprobe cannot inspect it
     */
    public VideoMetadata inspectVideo(String recordingFileName) throws IOException {
        if (recordingFileName == null || recordingFileName.isBlank()) {
            throw new IllegalArgumentException("A recording filename is required");
        }

        Path recording = recordingDirectory.resolve(recordingFileName).normalize();
        if (!recording.startsWith(recordingDirectory)) {
            throw new IllegalArgumentException("Recording path must be inside the configured recording directory");
        }
        Path realDirectory = recordingDirectory.toRealPath();
        Path realRecording = recording.toRealPath();
        if (!realRecording.startsWith(realDirectory)) {
            throw new IllegalArgumentException("Recording path must be inside the configured recording directory");
        }
        if (!Files.isRegularFile(realRecording, LinkOption.NOFOLLOW_LINKS)) {
            throw new NoSuchFileException(recording.toString());
        }

        String probeOutput = executeFfprobe(realRecording);
        return parseProbeOutput(probeOutput);
    }

    VideoMetadata parseProbeOutput(String probeOutput) throws IOException {
        JsonNode output = objectMapper.readTree(probeOutput);
        if (output == null) {
            throw new IOException("ffprobe returned empty output");
        }
        JsonNode streams = output.path("streams");
        if (!streams.isArray()) {
            throw new IOException("ffprobe output does not contain a streams array");
        }

        JsonNode videoStream = null;
        JsonNode audioStream = null;
        for (JsonNode stream : streams) {
            String streamType = stream.path("codec_type").asText();
            if ("video".equals(streamType) && videoStream == null) {
                videoStream = stream;
            } else if ("audio".equals(streamType) && audioStream == null) {
                audioStream = stream;
            }
        }
        if (videoStream == null) {
            throw new IOException("ffprobe output does not contain a video stream");
        }

        String duration = output.path("format").path("duration").asText(null);
        if (duration == null || duration.isBlank() || "N/A".equalsIgnoreCase(duration)) {
            duration = videoStream.path("duration").asText(null);
        }
        double durationSeconds = parseDuration(duration);
        int width = videoStream.path("width").asInt(-1);
        int height = videoStream.path("height").asInt(-1);
        String videoCodec = videoStream.path("codec_name").asText(null);
        if (width <= 0 || height <= 0 || videoCodec == null) {
            throw new IOException("ffprobe output is missing required video stream metadata");
        }

        VideoMetadata metadata = new VideoMetadata();
        metadata.setDurationSeconds(durationSeconds);
        metadata.setWidth(width);
        metadata.setHeight(height);
        metadata.setFrameRate(parseFrameRate(
                videoStream.path("avg_frame_rate").asText(null),
                videoStream.path("r_frame_rate").asText(null)));
        metadata.setVideoCodec(videoCodec);
        if (audioStream != null) {
            metadata.setAudioCodec(audioStream.path("codec_name").asText(null));
            int audioChannels = audioStream.path("channels").asInt(-1);
            metadata.setAudioChannels(audioChannels > 0 ? audioChannels : null);
        }
        return metadata;
    }

    private String executeFfprobe(Path recording) throws IOException {
        Path outputFile = Files.createTempFile("ffprobe-", ".out");
        try {
            Process process = new ProcessBuilder(
                    ffprobePath,
                    "-v", "error",
                    "-show_entries",
                    "format=duration:stream=codec_type,codec_name,width,height,duration,avg_frame_rate,r_frame_rate,channels",
                    "-of", "json",
                    recording.toString())
                    .redirectErrorStream(true)
                    .redirectOutput(outputFile.toFile())
                    .start();

            boolean completed;
            try {
                completed = process.waitFor(ffprobeTimeoutMs, TimeUnit.MILLISECONDS);
                if (!completed) {
                    process.destroyForcibly();
                    process.waitFor();
                    throw new IOException("ffprobe timed out after " + ffprobeTimeoutMs + " ms");
                }
            } catch (InterruptedException exception) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for ffprobe", exception);
            }

            String output = Files.readString(outputFile, StandardCharsets.UTF_8);
            int exitCode = process.exitValue();
            if (exitCode != 0) {
                log.error("ffprobe failed with exit code {} while inspecting a recording", exitCode);
                throw new IOException("ffprobe failed with exit code " + exitCode + ": " + output.trim());
            }
            return output;
        } finally {
            Files.deleteIfExists(outputFile);
        }
    }

    private double parseDuration(String value) throws IOException {
        if (value == null || value.isBlank()) {
            throw new IOException("ffprobe output does not contain a valid duration");
        }
        double durationSeconds;
        try {
            durationSeconds = Double.parseDouble(value);
        } catch (NumberFormatException exception) {
            throw new IOException("ffprobe output does not contain a valid duration", exception);
        }
        if (Double.isFinite(durationSeconds) && durationSeconds >= 0) {
            return durationSeconds;
        }
        throw new IOException("ffprobe output does not contain a valid duration");
    }

    private Double parseFrameRate(String averageRate, String nominalRate) {
        Double parsedAverageRate = parseRate(averageRate);
        return parsedAverageRate != null ? parsedAverageRate : parseRate(nominalRate);
    }

    private Double parseRate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String[] fraction = value.split("/", -1);
        if (fraction.length > 2) {
            return null;
        }
        try {
            double numerator = Double.parseDouble(fraction[0]);
            double denominator = fraction.length == 2 ? Double.parseDouble(fraction[1]) : 1;
            double frameRate = numerator / denominator;
            return numerator > 0 && denominator > 0 && Double.isFinite(frameRate) ? frameRate : null;
        } catch (NumberFormatException exception) {
            return null;
        }
    }
}
