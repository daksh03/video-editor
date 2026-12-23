package com.ai.video.editor.facade;

import com.ai.video.editor.dto.ScreenSamplingResult;

import java.io.IOException;

public interface ScreenSamplingFacade {
    ScreenSamplingResult sampleScreens(String jobId) throws IOException;
}
