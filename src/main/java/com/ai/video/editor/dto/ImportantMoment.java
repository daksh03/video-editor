package com.ai.video.editor.dto;

import lombok.Data;

@Data
public class ImportantMoment {
    private int ply;
    private String bestMove;
    private String classification;
    private Double loss;
    private Integer mateBefore;
    private Integer mateAfter;
    private Integer bestMoveMate;
    private Integer playedMoveMate;
    private String text;
}
