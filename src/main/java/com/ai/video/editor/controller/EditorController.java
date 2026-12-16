package com.ai.video.editor.controller;

import com.ai.video.editor.dto.VideoJobRequest;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class EditorController {

//  Post method which will receive JSON request from my window machine
    @PostMapping("/video-request")
    public void receiveVideoRequest(@RequestBody VideoJobRequest request) {
        System.out.println("Received video request: " + request);

    }
}
