package com.ai.video.editor.facade;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

public interface FrameExtractionFacade {
    List<Path> extractFrames(String jobId, String recordingFileName, List<Double> timestampsSeconds)
            throws IOException;
}
