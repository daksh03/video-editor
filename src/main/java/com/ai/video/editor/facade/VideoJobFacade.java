package com.ai.video.editor.facade;

import com.ai.video.editor.dto.VideoJobRequest;
import com.ai.video.editor.dto.VideoJobResponse;

public interface VideoJobFacade {
    VideoJobResponse receiveVideoRequest(VideoJobRequest request);

    VideoJobResponse associateRecording(String jobId, String fileName);
}
