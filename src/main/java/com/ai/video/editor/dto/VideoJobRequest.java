package com.ai.video.editor.dto;

import lombok.Data;

@Data
public class VideoJobRequest {
    private String jobId;
    private ChessAgentResponse chessResponse;
}
