package com.ai.video.editor.controller;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class EditorController {

//  Post method which will receive JSON request from my windows machine
    @PostMapping("/video-request")
    public void receiveVideoRequest(@RequestBody String request) {
        System.out.println("Received video request: " + request);

    }

}
