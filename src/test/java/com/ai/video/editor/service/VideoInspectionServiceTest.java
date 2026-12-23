package com.ai.video.editor.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Assumptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
class VideoInspectionServiceTest {
    @Autowired
    private ObjectMapper objectMapper;

    @TempDir
    Path temporaryDirectory;

    @Test
    void rejectsRecordingSymlinkThatResolvesOutsideConfiguredDirectory() throws IOException {
        Path recordings = Files.createDirectory(temporaryDirectory.resolve("recordings"));
        Path externalFile = Files.writeString(temporaryDirectory.resolve("outside.mp4"), "video");
        Files.createSymbolicLink(recordings.resolve("linked.mp4"), externalFile);
        VideoInspectionService service = new VideoInspectionService(objectMapper, recordings.toString(), "ffprobe");

        assertThrows(IllegalArgumentException.class, () -> service.inspectVideo("linked.mp4"));
    }

    @Test
    void stopsFfprobeWhenConfiguredTimeoutExpires() throws IOException {
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/bin/sh"))
                && Files.isExecutable(Path.of("/bin/sleep")));
        Path recordings = Files.createDirectory(temporaryDirectory.resolve("timeout-recordings"));
        Files.writeString(recordings.resolve("video.mp4"), "video");
        Path slowFfprobe = Files.writeString(temporaryDirectory.resolve("slow-ffprobe"),
                "#!/bin/sh\nexec /bin/sleep 5\n");
        assertTrue(slowFfprobe.toFile().setExecutable(true));
        VideoInspectionService service =
                new VideoInspectionService(objectMapper, recordings.toString(), slowFfprobe.toString(), 100);

        IOException exception = assertThrows(IOException.class, () -> service.inspectVideo("video.mp4"));

        assertTrue(exception.getMessage().contains("timed out"));
    }

    @Test
    void parsesVideoAndAudioMetadata() throws IOException {
        VideoInspectionService service = new VideoInspectionService(objectMapper, "recordings", "ffprobe");
        String output = """
                {
                  "streams": [
                    {
                      "codec_type": "video",
                      "codec_name": "h264",
                      "width": 1920,
                      "height": 1080,
                      "avg_frame_rate": "30000/1001",
                      "r_frame_rate": "30/1"
                    },
                    {
                      "codec_type": "audio",
                      "codec_name": "aac",
                      "channels": 2
                    }
                  ],
                  "format": { "duration": "12.5" }
                }
                """;

        var metadata = service.parseProbeOutput(output);

        assertEquals(12.5, metadata.getDurationSeconds(), 0.00001);
        assertEquals(1920, metadata.getWidth());
        assertEquals(1080, metadata.getHeight());
        assertEquals(30000.0 / 1001.0, metadata.getFrameRate(), 0.00001);
        assertEquals("h264", metadata.getVideoCodec());
        assertEquals("aac", metadata.getAudioCodec());
        assertEquals(2, metadata.getAudioChannels());
    }

    @Test
    void supportsVideosWithoutAudioAndFallsBackToNominalFrameRate() throws IOException {
        VideoInspectionService service = new VideoInspectionService(objectMapper, "recordings", "ffprobe");
        String output = """
                {
                  "streams": [
                    {
                      "codec_type": "video",
                      "codec_name": "hevc",
                      "width": 1280,
                      "height": 720,
                      "duration": "4",
                      "avg_frame_rate": "0/0",
                      "r_frame_rate": "25/1"
                    }
                  ],
                  "format": { "duration": "N/A" }
                }
                """;

        var metadata = service.parseProbeOutput(output);

        assertEquals(4.0, metadata.getDurationSeconds(), 0.00001);
        assertEquals(25.0, metadata.getFrameRate(), 0.00001);
        assertNull(metadata.getAudioCodec());
        assertNull(metadata.getAudioChannels());
    }
}
