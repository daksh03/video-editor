package com.ai.video.editor.dto;

import java.util.List;

public record ScreenDetectionResult(
        String jobId,
        int sampledFrameCount,
        int chessGameCount,
        int otherScreenCount,
        int uncertainCount,
        List<ScreenFrameClassification> frames) {
}
