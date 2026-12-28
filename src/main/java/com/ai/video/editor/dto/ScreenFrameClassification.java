package com.ai.video.editor.dto;

public record ScreenFrameClassification(
        String fileName,
        double timestampSeconds,
        Classification classification,
        String reason,
        Double confidence,
        DetectionSource detectionSource) {

    public enum Classification {
        CHESS_GAME,
        OTHER_SCREEN,
        UNCERTAIN
    }

    public enum DetectionSource {
        OPENCV,
        OLLAMA
    }
}
