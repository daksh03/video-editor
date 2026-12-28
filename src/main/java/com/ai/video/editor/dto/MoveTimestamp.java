package com.ai.video.editor.dto;

public record MoveTimestamp(
        int ply,
        String san,
        double timestampSeconds,
        String timestampSource) {
}
