package com.ai.video.editor.dto;

import java.util.List;

public record FrameExtractionRequest(List<Double> timestampsSeconds) {
}
