package com.ai.video.editor.facade;

import com.ai.video.editor.dto.GameplaySegmentResult;

import java.io.IOException;

public interface GameplaySegmentFacade {
    GameplaySegmentResult detectGameplaySegments(String jobId) throws IOException;
}
