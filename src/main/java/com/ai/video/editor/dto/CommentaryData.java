package com.ai.video.editor.dto;

import lombok.Data;

import java.util.List;

@Data
public class CommentaryData {
    private String intro;
    private List<CommentaryItem> commentary;
    private String outro;
}
