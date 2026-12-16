package com.ai.video.editor.controller;

import com.ai.video.editor.dto.VideoJobRequest;
import com.ai.video.editor.dto.VideoJobResponse;
import com.ai.video.editor.facade.VideoJobFacade;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class EditorController {
    private VideoJobFacade videoJobFacade;

    @Autowired
    public void setVideoJobFacade(VideoJobFacade videoJobFacade) {
        this.videoJobFacade = videoJobFacade;
    }

    @PostMapping("/video-request")
    public ResponseEntity<VideoJobResponse> receiveVideoRequest(@RequestBody VideoJobRequest request) {
        return ResponseEntity.accepted().body(videoJobFacade.receiveVideoRequest(request));
    }
}
