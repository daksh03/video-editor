package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.ChessAgentResponse;
import com.ai.video.editor.dto.RecordingInfo;
import com.ai.video.editor.dto.VideoJobRequest;
import com.ai.video.editor.dto.VideoMetadata;
import com.ai.video.editor.enums.VideoJobStatus;
import com.ai.video.editor.facade.RecordingDiscoveryFacade;
import com.ai.video.editor.service.VideoInspectionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RecordingAssociationTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void inspectsAndSavesSelectedRecordingAndUpdatesJobStatus() throws IOException {
        Path recordingFile = Files.writeString(temporaryDirectory.resolve("game.mp4"), "original video");
        RecordingInfo recording = new RecordingInfo();
        recording.setFileName("game.mp4");
        recording.setFilePath(recordingFile.toRealPath().toString());
        recording.setFileSize(Files.size(recordingFile));
        recording.setLastModified(Files.getLastModifiedTime(recordingFile).toMillis());

        RecordingDiscoveryFacade discoveryFacade = mock(RecordingDiscoveryFacade.class);
        when(discoveryFacade.discoverRecordings()).thenReturn(List.of(recording));
        VideoInspectionService inspectionService = mock(VideoInspectionService.class);
        when(inspectionService.inspectVideo("game.mp4")).thenReturn(new VideoMetadata());

        Path jobsDirectory = Files.createDirectory(temporaryDirectory.resolve("jobs"));
        VideoJobFacadeImpl facade = new VideoJobFacadeImpl(
                new ObjectMapper(), jobsDirectory.toString(), discoveryFacade, inspectionService);
        facade.receiveVideoRequest(requestFor("job-1"));

        var response = facade.associateRecording("job-1", "game.mp4");

        assertEquals(VideoJobStatus.RECORDING_SELECTED, response.getStatus());
        assertEquals("original video", Files.readString(recordingFile));
        String metadata = Files.readString(jobsDirectory.resolve("job-1/metadata.json"));
        assertTrue(metadata.contains("\"fileName\" : \"game.mp4\""));
        assertTrue(metadata.contains("\"durationSeconds\""));
        assertTrue(Files.readString(jobsDirectory.resolve("job-1/status.json"))
                .contains("\"status\" : \"RECORDING_SELECTED\""));
        verify(discoveryFacade, times(2)).discoverRecordings();
        verify(inspectionService).inspectVideo("game.mp4");
    }

    @Test
    void rejectsFilesystemPathsBeforeDiscoveryOrInspection() throws IOException {
        RecordingDiscoveryFacade discoveryFacade = mock(RecordingDiscoveryFacade.class);
        VideoInspectionService inspectionService = mock(VideoInspectionService.class);
        Path jobsDirectory = Files.createDirectory(temporaryDirectory.resolve("jobs"));
        VideoJobFacadeImpl facade = new VideoJobFacadeImpl(
                new ObjectMapper(), jobsDirectory.toString(), discoveryFacade, inspectionService);

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> facade.associateRecording("job-1", "../outside.mp4"));

        assertEquals(HttpStatus.BAD_REQUEST, exception.getStatusCode());
        verify(discoveryFacade, times(0)).discoverRecordings();
        verify(inspectionService, times(0)).inspectVideo("outside.mp4");
    }

    private VideoJobRequest requestFor(String jobId) {
        ChessAgentResponse chessResponse = new ChessAgentResponse();
        chessResponse.setCommentaryStatus("SUCCESS");
        VideoJobRequest request = new VideoJobRequest();
        request.setJobId(jobId);
        request.setChessResponse(chessResponse);
        return request;
    }
}
