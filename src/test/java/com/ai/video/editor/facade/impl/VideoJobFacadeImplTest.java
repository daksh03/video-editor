package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.ChessAgentResponse;
import com.ai.video.editor.dto.VideoJobRequest;
import com.ai.video.editor.enums.VideoJobStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
class VideoJobFacadeImplTest {
    @Autowired
    private VideoJobFacadeImpl videoJobFacade;

    @TempDir
    Path tempDirectory;

    @Test
    void createsJobFilesAndReturnsReceivedStatus() throws IOException {
        videoJobFacade.setJobsDirectory(tempDirectory.toString());

        var response = videoJobFacade.receiveVideoRequest(requestFor("job-1"));

        Path jobDirectory = tempDirectory.resolve("job-1");
        assertEquals("job-1", response.getJobId());
        assertEquals(VideoJobStatus.RECEIVED, response.getStatus());
        assertTrue(Files.readString(jobDirectory.resolve("chess-agent-response.json"))
                .contains("\"commentaryStatus\" : \"SUCCESS\""));
        assertTrue(Files.readString(jobDirectory.resolve("status.json")).contains("\"status\" : \"RECEIVED\""));
    }

    @Test
    void rejectsDuplicateJobIds() {
        videoJobFacade.setJobsDirectory(tempDirectory.toString());
        videoJobFacade.receiveVideoRequest(requestFor("job-1"));

        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> videoJobFacade.receiveVideoRequest(requestFor("job-1")));

        assertEquals(HttpStatus.CONFLICT, exception.getStatusCode());
    }

    private VideoJobRequest requestFor(String jobId) {
        var chessResponse = new ChessAgentResponse();
        chessResponse.setCommentaryStatus("SUCCESS");

        var request = new VideoJobRequest();
        request.setJobId(jobId);
        request.setChessResponse(chessResponse);
        return request;
    }
}
