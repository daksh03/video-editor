package com.ai.video.editor.dto;

public record ShortVideoRenderResult(
        String jobId,
        String status,
        String outputFileName,
        double durationSeconds,
        int synchronizedPlyCount,
        int commentaryCueCount,
        String synchronizationStrategy) {
}
