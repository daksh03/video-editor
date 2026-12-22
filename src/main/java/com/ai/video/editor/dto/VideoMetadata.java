package com.ai.video.editor.dto;

import lombok.Data;

@Data
public class VideoMetadata {
    private double durationSeconds;
    private int width;
    private int height;
    /** Frames per second, or null when ffprobe cannot determine the rate. */
    private Double frameRate;
    private String videoCodec;
    private String audioCodec;
    private Integer audioChannels;
}
