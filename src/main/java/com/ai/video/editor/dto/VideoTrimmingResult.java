package com.ai.video.editor.dto;

import java.util.List;

public record VideoTrimmingResult(
        String jobId,
        int clipCount,
        List<TrimmedSegment> clips) {
}
