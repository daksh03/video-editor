package com.ai.video.editor.dto;

import lombok.Data;

import java.util.List;

@Data
public class ChessAgentResponse {
    private String commentaryStatus;
    private CommentaryData commentary;
    private String commentaryError;
    private String analysis;

    @Data
    public static class CommentaryLine {
        private int ply;
        private String text;
    }
}