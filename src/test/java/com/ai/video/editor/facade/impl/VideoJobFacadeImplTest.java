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
    void createsJobFilesAndReturnsReceivedStatus() throws IOException {
        VideoJobFacadeImpl videoJobFacade = newVideoJobFacade();

        var response = videoJobFacade.receiveVideoRequest(requestFor("job-1", "C:\\Videos\\game.mp4"));

        Path jobDirectory = tempDirectory.resolve("job-1");
        assertEquals("job-1", response.getJobId());
        assertEquals(VideoJobStatus.RECEIVED, response.getStatus());
        String savedRequest = Files.readString(jobDirectory.resolve("request.json"));
        assertTrue(savedRequest.contains("\"jobId\" : \"job-1\""));
        assertTrue(savedRequest.contains("\"recordingFile\" : \"C:\\\\Videos\\\\game.mp4\""));
        assertTrue(Files.readString(jobDirectory.resolve("chess-agent-response.json"))
                .contains("\"commentaryStatus\" : \"SUCCESS\""));
        assertTrue(Files.readString(jobDirectory.resolve("status.json")).contains("\"status\" : \"RECEIVED\""));
        assertTrue(Files.readString(jobDirectory.resolve("status.json")).contains("\"recordingFileName\" : \"game.mp4\""));
        try (Stream<Path> files = Files.list(tempDirectory)) {
            assertTrue(files.noneMatch(path -> path.getFileName().toString().startsWith(".tmp-job-")));
        }
    }

    @Test
    void rejectsDuplicateJobIds() {
        VideoJobFacadeImpl videoJobFacade = newVideoJobFacade();
        videoJobFacade.receiveVideoRequest(requestFor("job-1", "game-1.mp4"));

        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> videoJobFacade.receiveVideoRequest(requestFor("job-1", "game-2.mp4")));

        assertEquals(HttpStatus.CONFLICT, exception.getStatusCode());
    }

    @Test
    void rejectsDuplicateRecordingFileNamesAcrossJobs() {
        VideoJobFacadeImpl videoJobFacade = newVideoJobFacade();
        videoJobFacade.receiveVideoRequest(requestFor("job-1", "C:\\Videos\\game.mp4"));

        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> videoJobFacade.receiveVideoRequest(requestFor("job-2", "/recordings/game.mp4")));

        assertEquals(HttpStatus.CONFLICT, exception.getStatusCode());
    }

    private VideoJobFacadeImpl newVideoJobFacade() {
        return new VideoJobFacadeImpl(objectMapper, tempDirectory.toString());
    }

    private VideoJobRequest requestFor(String jobId, String recordingFile) {
        var chessResponse = new ChessAgentResponse();
        chessResponse.setCommentaryStatus("SUCCESS");

        var request = new VideoJobRequest();
        request.setJobId(jobId);
        request.setRecordingFile(recordingFile);
        request.setChessResponse(chessResponse);
        return request;
    }
}
