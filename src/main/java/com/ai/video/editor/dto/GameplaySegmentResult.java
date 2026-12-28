package com.ai.video.editor.dto;

import java.util.List;

public record GameplaySegmentResult(
        String jobId,
        int classifiedFrameCount,
        int gameplayFrameCount,
        int ignoredGameplayFrameCount,
        List<GameplaySegment> segments) {
}
