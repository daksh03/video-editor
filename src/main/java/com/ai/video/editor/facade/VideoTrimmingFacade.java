package com.ai.video.editor.facade;

import com.ai.video.editor.dto.VideoTrimmingResult;

import java.io.IOException;

public interface VideoTrimmingFacade {
    VideoTrimmingResult trimGameplaySegments(String jobId) throws IOException;
}
