package com.ai.video.editor.dto;

public record ScreenFrameImage(String fileName, double timestampSeconds, byte[] imageBytes) {
}
