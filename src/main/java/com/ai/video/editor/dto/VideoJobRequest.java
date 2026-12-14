package com.ai.video.editor.dto;

import lombok.Data;

import java.util.List;

@Data
public class VideoJobRequest {
    private String jobId;
    private String recordingFile;
    private String hook;
    private List<CommentaryItem> commentary;
}
