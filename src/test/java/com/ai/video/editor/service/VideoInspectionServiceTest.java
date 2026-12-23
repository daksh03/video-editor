package com.ai.video.editor.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
