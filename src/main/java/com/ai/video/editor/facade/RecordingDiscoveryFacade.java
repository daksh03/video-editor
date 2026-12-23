package com.ai.video.editor.facade;

import java.util.List;

import com.ai.video.editor.dto.RecordingInfo;

public interface RecordingDiscoveryFacade {
    List<RecordingInfo> discoverRecordings();
}
