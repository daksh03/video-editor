package com.ai.video.editor.dto;

import lombok.Data;

import java.util.List;

@Data
public class ChessAgentResponse {
    private String commentaryStatus;
    private Commentary commentary;
    private String commentaryError;

    @Data
    public static class Commentary {
        private String intro;
        private List<CommentaryLine> commentary;
        private String outro;
    }

    @Data
    public static class CommentaryLine {
        private int ply;
        private String text;
    }
}