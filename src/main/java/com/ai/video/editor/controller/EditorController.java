package com.ai.video.editor.controller;

import com.ai.video.editor.dto.RecordingInfo;
import com.ai.video.editor.dto.RecordingSelectionRequest;
import com.ai.video.editor.dto.VideoJobRequest;
import com.ai.video.editor.dto.VideoJobResponse;
import com.ai.video.editor.facade.RecordingDiscoveryFacade;
import com.ai.video.editor.facade.VideoJobFacade;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@RestController
public class EditorController {
    private VideoJobFacade videoJobFacade;
    private RecordingDiscoveryFacade recordingDiscoveryFacade;

    @Autowired
    public void setVideoJobFacade(VideoJobFacade videoJobFacade) {
        this.videoJobFacade = videoJobFacade;
    }

    @Autowired
    public void setRecordingDiscoveryFacade(RecordingDiscoveryFacade recordingDiscoveryFacade) {
        this.recordingDiscoveryFacade = recordingDiscoveryFacade;
    }

    @GetMapping("/api/recordings")
    public List<RecordingInfo> listRecordings() {
        return recordingDiscoveryFacade.discoverRecordings();
    }

    @PostMapping("/api/video-jobs/{jobId}/recording")
    public ResponseEntity<VideoJobResponse> associateRecording(
            @PathVariable String jobId,
            @RequestBody RecordingSelectionRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A recording filename is required");
        }
        return ResponseEntity.ok(videoJobFacade.associateRecording(jobId, request.fileName()));
    }

    @PostMapping("/video-request")
    public ResponseEntity<VideoJobResponse> receiveVideoRequest(@RequestBody VideoJobRequest request) {
        return ResponseEntity.accepted().body(videoJobFacade.receiveVideoRequest(request));
    }
}
