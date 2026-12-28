package com.ai.video.editor.facade;

import com.ai.video.editor.dto.ShortVideoRenderResult;
import com.ai.video.editor.dto.VideoTrimmingResult;

import java.io.IOException;

public interface ShortVideoRenderingFacade {
    ShortVideoRenderResult renderShort(String jobId, VideoTrimmingResult trimmingResult) throws IOException;
}
