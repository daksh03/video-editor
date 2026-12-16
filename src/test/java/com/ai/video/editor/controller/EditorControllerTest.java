package com.ai.video.editor.controller;

import com.ai.video.editor.dto.VideoJobRequest;
import com.ai.video.editor.dto.VideoJobResponse;
import com.ai.video.editor.enums.VideoJobStatus;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class EditorControllerTest {
    private MockMvc mockMvc;

    private VideoJobFacade videoJobFacade;

    @BeforeEach
    void setUp() {
        videoJobFacade = mock(VideoJobFacade.class);
        EditorController controller = new EditorController();
        controller.setVideoJobFacade(videoJobFacade);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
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
