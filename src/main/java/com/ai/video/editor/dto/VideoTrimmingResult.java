package com.ai.video.editor.dto;

public record VideoTrimmingResult(
        String jobId,
        String status,
        String outputFileName,
        double durationSeconds,
        int includedGameplaySegmentCount) {
}
