package com.ai.video.editor.controller;

import com.ai.video.editor.dto.RecordingInfo;
import com.ai.video.editor.dto.VideoJobRequest;
import com.ai.video.editor.dto.VideoJobResponse;
import com.ai.video.editor.enums.VideoJobStatus;
import com.ai.video.editor.facade.RecordingDiscoveryFacade;
import com.ai.video.editor.facade.VideoJobFacade;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class EditorControllerTest {
    private MockMvc mockMvc;

    private VideoJobFacade videoJobFacade;
    private RecordingDiscoveryFacade recordingDiscoveryFacade;

    @BeforeEach
    void setUp() {
        videoJobFacade = mock(VideoJobFacade.class);
        recordingDiscoveryFacade = mock(RecordingDiscoveryFacade.class);
        EditorController controller = new EditorController();
        controller.setVideoJobFacade(videoJobFacade);
        controller.setRecordingDiscoveryFacade(recordingDiscoveryFacade);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void getRecordingsReturnsDiscoveredFileInformation() throws Exception {
        RecordingInfo recording = new RecordingInfo();
        recording.setFileName("game.mp4");
        recording.setFilePath("/recordings/game.mp4");
        recording.setFileSize(128L);
        recording.setLastModified(1000L);
        when(recordingDiscoveryFacade.discoverRecordings()).thenReturn(java.util.List.of(recording));

        mockMvc.perform(get("/api/recordings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].fileName").value("game.mp4"))
                .andExpect(jsonPath("$[0].fileSize").value(128))
                .andExpect(jsonPath("$[0].lastModified").value(1000));
    }

    @Test
    void postRecordingSelectionPassesFilenameAndReturnsUpdatedStatus() throws Exception {
        when(videoJobFacade.associateRecording("job-1", "game.mp4"))
                .thenReturn(new VideoJobResponse("job-1", VideoJobStatus.RECORDING_SELECTED, "Recording selected"));

        mockMvc.perform(post("/api/video-jobs/job-1/recording")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"game.mp4\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RECORDING_SELECTED"));

        verify(videoJobFacade).associateRecording("job-1", "game.mp4");
    }

    @Test
    void postVideoRequestDeserializesCommentaryResponseFields() throws Exception {
        when(videoJobFacade.receiveVideoRequest(any(VideoJobRequest.class)))
                .thenReturn(new VideoJobResponse("job-1", VideoJobStatus.WAITING_FOR_RECORDING, "Job accepted"));
        String request = """
                {
                  "jobId": "job-1",
                  "chessResponse": {
                    "commentary": {
                      "intro": "A sharp opening.",
                      "commentary": [{ "ply": 4, "text": "Black develops a knight." }],
                      "outro": "White wins the game."
                    }
                  }
                }
                """;

        mockMvc.perform(post("/video-request")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(request))
                .andExpect(status().isAccepted());

        ArgumentCaptor<VideoJobRequest> requestCaptor = ArgumentCaptor.forClass(VideoJobRequest.class);
        verify(videoJobFacade).receiveVideoRequest(requestCaptor.capture());
        var commentary = requestCaptor.getValue().getChessResponse().getCommentary();
        assertEquals("A sharp opening.", commentary.getIntro());
        assertEquals(4, commentary.getCommentary().getFirst().ply());
        assertEquals("Black develops a knight.", commentary.getCommentary().getFirst().text());
        assertEquals("White wins the game.", commentary.getOutro());
    }

    @Test
    void postVideoRequestAllowsMissingOutro() throws Exception {
        when(videoJobFacade.receiveVideoRequest(any(VideoJobRequest.class)))
                .thenReturn(new VideoJobResponse("job-2", VideoJobStatus.WAITING_FOR_RECORDING, "Job accepted"));
        String request = """
                {
                  "jobId": "job-2",
                  "chessResponse": {
                    "commentary": {
                      "intro": "A sharp opening.",
                      "commentary": [{ "ply": 4, "text": "Black develops a knight." }]
                    }
                  }
                }
                """;

        mockMvc.perform(post("/video-request")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(request))
                .andExpect(status().isAccepted());

        ArgumentCaptor<VideoJobRequest> requestCaptor = ArgumentCaptor.forClass(VideoJobRequest.class);
        verify(videoJobFacade).receiveVideoRequest(requestCaptor.capture());
        assertNull(requestCaptor.getValue().getChessResponse().getCommentary().getOutro());
    }
}
