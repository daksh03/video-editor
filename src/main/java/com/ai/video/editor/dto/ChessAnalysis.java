package com.ai.video.editor.dto;

import lombok.Data;

import java.util.List;

@Data
public class ChessAnalysis {
    private String pgn;
    private List<ImportantMoment> importantMoments;
}