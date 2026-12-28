package com.ai.video.editor.dto;

public record TrimmedSegment(
        String fileName,
        double startTimeSeconds,
        double endTimeSeconds,
        double durationSeconds) {
}
