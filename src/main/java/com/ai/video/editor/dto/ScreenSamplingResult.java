package com.ai.video.editor.dto;

import java.util.List;

public record ScreenSamplingResult(
        String outputDirectory,
        double sampleIntervalSeconds,
        int maxFrameWidth,
        List<FrameSample> frames) {

    public record FrameSample(String fileName, double timestampSeconds) {
    }
}
