package com.ai.video.editor.dto;

import lombok.Data;

@Data
public class RecordingInfo {
    private String fileName;
    private long fileSize;
    private long lastModified;
    private String filePath;
}
