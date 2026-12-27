package com.ai.video.editor.facade;

import com.ai.video.editor.dto.ScreenDetectionResult;

import java.io.IOException;

public interface ScreenDetectionFacade {
    ScreenDetectionResult detectScreens(String jobId) throws IOException;
}
