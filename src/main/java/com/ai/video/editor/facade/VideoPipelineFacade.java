package com.ai.video.editor.facade;

import com.ai.video.editor.dto.ShortVideoRenderResult;

import java.io.IOException;

public interface VideoPipelineFacade {
    ShortVideoRenderResult processJob(String jobId) throws IOException;
}
