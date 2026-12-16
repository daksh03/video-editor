package com.ai.video.editor.facade.impl;

import com.ai.video.editor.controller.EditorController;
import com.ai.video.editor.dto.ChessAgentResponse;
import com.ai.video.editor.dto.VideoJobRequest;
import com.ai.video.editor.enums.VideoJobStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
class VideoJobFacadeImplTest {
    @Autowired
    private ObjectMapper objectMapper;

    @TempDir
    Path tempDirectory;

    @Test
    void createsJobFilesAndReturnsWaitingForRecordingStatus() throws IOException {
        VideoJobFacadeImpl videoJobFacade = newVideoJobFacade();

        var response = videoJobFacade.receiveVideoRequest(requestFor("job-1"));

        Path jobDirectory = tempDirectory.resolve("job-1");
        assertEquals("job-1", response.getJobId());
        assertEquals(VideoJobStatus.WAITING_FOR_RECORDING, response.getStatus());
        String savedRequest = Files.readString(jobDirectory.resolve("request.json"));
        assertTrue(savedRequest.contains("\"jobId\" : \"job-1\""));
        assertTrue(Files.readString(jobDirectory.resolve("chess-agent-response.json"))
                .contains("\"commentaryStatus\" : \"SUCCESS\""));
        assertTrue(Files.readString(jobDirectory.resolve("status.json"))
                .contains("\"status\" : \"WAITING_FOR_RECORDING\""));
        try (Stream<Path> files = Files.list(tempDirectory)) {
            assertTrue(files.noneMatch(path -> path.getFileName().toString().startsWith(".tmp-job-")));
        }
    }

    @Test
    void identicalRepeatedRequestReturnsAccepted() {
        VideoJobFacadeImpl videoJobFacade = newVideoJobFacade();
        EditorController controller = new EditorController();
        controller.setVideoJobFacade(videoJobFacade);
        controller.receiveVideoRequest(requestFor("job-1"));

        var response = controller.receiveVideoRequest(requestFor("job-1"));

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        assertEquals(VideoJobStatus.WAITING_FOR_RECORDING, response.getBody().getStatus());
    }

    @Test
    void repeatedRequestWithDifferentPayloadReturnsConflict() {
        VideoJobFacadeImpl videoJobFacade = newVideoJobFacade();
        videoJobFacade.receiveVideoRequest(requestFor("job-1", "SUCCESS"));

        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> videoJobFacade.receiveVideoRequest(requestFor("job-1", "FAILED")));

        assertEquals(HttpStatus.CONFLICT, exception.getStatusCode());
    }

    private VideoJobFacadeImpl newVideoJobFacade() {
        return new VideoJobFacadeImpl(objectMapper, tempDirectory.toString());
    }

    private VideoJobRequest requestFor(String jobId) {
        return requestFor(jobId, "SUCCESS");
    }

    private VideoJobRequest requestFor(String jobId, String commentaryStatus) {
        var chessResponse = new ChessAgentResponse();
        chessResponse.setCommentaryStatus(commentaryStatus);

        var request = new VideoJobRequest();
        request.setJobId(jobId);
        request.setChessResponse(chessResponse);
        return request;
    }
}
