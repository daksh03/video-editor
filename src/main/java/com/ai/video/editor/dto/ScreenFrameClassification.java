package com.ai.video.editor.dto;

public record ScreenFrameClassification(
        String fileName,
        double timestampSeconds,
        Classification classification,
        String reason) {

    public enum Classification {
        CHESS_GAME,
        OTHER_SCREEN,
        UNCERTAIN
    }
}
