package com.ai.video.editor.dto;

public record GameplaySegment(
        int segmentNumber,
        double startTimeSeconds,
        double endTimeSeconds,
        double durationSeconds,
        int detectedGameplayFrames) {
}
