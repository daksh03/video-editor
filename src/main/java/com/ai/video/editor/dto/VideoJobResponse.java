package com.ai.video.editor.dto;

import com.ai.video.editor.enums.VideoJobStatus;
import lombok.AllArgsConstructor;
import lombok.Data;

@Data
@AllArgsConstructor
public class VideoJobResponse {
    private String jobId;
    private VideoJobStatus status;
    private String message;
}
