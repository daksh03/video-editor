package com.ai.video.editor.facade;

import com.ai.video.editor.dto.ScreenFrameClassification;
import com.ai.video.editor.dto.ScreenFrameImage;

import java.io.IOException;
import java.util.List;

public interface OllamaVisionFacade {
    List<ScreenFrameClassification> classifyFrames(List<ScreenFrameImage> frames) throws IOException;
}
