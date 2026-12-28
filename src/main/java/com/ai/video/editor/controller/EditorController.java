package com.ai.video.editor.controller;

import com.ai.video.editor.dto.FrameExtractionRequest;
import com.ai.video.editor.dto.GameplaySegmentResult;
import com.ai.video.editor.dto.RecordingInfo;
import com.ai.video.editor.dto.RecordingSelectionRequest;
import com.ai.video.editor.dto.ScreenDetectionResult;
import com.ai.video.editor.dto.ScreenSamplingResult;
import com.ai.video.editor.dto.ShortVideoRenderResult;
import com.ai.video.editor.dto.VideoJobRequest;
import com.ai.video.editor.dto.VideoJobResponse;
import com.ai.video.editor.dto.VideoTrimmingResult;
import com.ai.video.editor.facade.FrameExtractionFacade;
import com.ai.video.editor.facade.GameplaySegmentFacade;
import com.ai.video.editor.facade.RecordingDiscoveryFacade;
import com.ai.video.editor.facade.ScreenDetectionFacade;
import com.ai.video.editor.facade.ScreenSamplingFacade;
import com.ai.video.editor.facade.VideoJobFacade;
import com.ai.video.editor.facade.VideoPipelineFacade;
import com.ai.video.editor.facade.VideoTrimmingFacade;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.List;

@RestController
@Slf4j
public class EditorController {
    private VideoJobFacade videoJobFacade;
    private RecordingDiscoveryFacade recordingDiscoveryFacade;
    private FrameExtractionFacade frameExtractionFacade;
    private ScreenSamplingFacade screenSamplingFacade;
    private ScreenDetectionFacade screenDetectionFacade;
    private GameplaySegmentFacade gameplaySegmentFacade;
    private VideoTrimmingFacade videoTrimmingFacade;
    private VideoPipelineFacade videoPipelineFacade;

    @Autowired
    public EditorController(
            VideoJobFacade videoJobFacade,
            RecordingDiscoveryFacade recordingDiscoveryFacade,
            FrameExtractionFacade frameExtractionFacade,
            ScreenSamplingFacade screenSamplingFacade,
            ScreenDetectionFacade screenDetectionFacade,
            GameplaySegmentFacade gameplaySegmentFacade,
            VideoTrimmingFacade videoTrimmingFacade,
            VideoPipelineFacade videoPipelineFacade) {
        this.videoJobFacade = videoJobFacade;
        this.recordingDiscoveryFacade = recordingDiscoveryFacade;
        this.frameExtractionFacade = frameExtractionFacade;
        this.screenSamplingFacade = screenSamplingFacade;
        this.screenDetectionFacade = screenDetectionFacade;
        this.gameplaySegmentFacade = gameplaySegmentFacade;
        this.videoTrimmingFacade = videoTrimmingFacade;
        this.videoPipelineFacade = videoPipelineFacade;
    }

    public EditorController() {
    }

    public void setVideoJobFacade(VideoJobFacade videoJobFacade) {
        this.videoJobFacade = videoJobFacade;
    }

    public void setRecordingDiscoveryFacade(RecordingDiscoveryFacade recordingDiscoveryFacade) {
        this.recordingDiscoveryFacade = recordingDiscoveryFacade;
    }

    public void setFrameExtractionFacade(FrameExtractionFacade frameExtractionFacade) {
        this.frameExtractionFacade = frameExtractionFacade;
    }

    public void setScreenSamplingFacade(ScreenSamplingFacade screenSamplingFacade) {
        this.screenSamplingFacade = screenSamplingFacade;
    }

    public void setScreenDetectionFacade(ScreenDetectionFacade screenDetectionFacade) {
        this.screenDetectionFacade = screenDetectionFacade;
    }

    public void setGameplaySegmentFacade(GameplaySegmentFacade gameplaySegmentFacade) {
        this.gameplaySegmentFacade = gameplaySegmentFacade;
    }

    public void setVideoTrimmingFacade(VideoTrimmingFacade videoTrimmingFacade) {
        this.videoTrimmingFacade = videoTrimmingFacade;
    }

    public void setVideoPipelineFacade(VideoPipelineFacade videoPipelineFacade) {
        this.videoPipelineFacade = videoPipelineFacade;
    }

    @GetMapping("/api/recordings")
    public List<RecordingInfo> listRecordings() {
        return recordingDiscoveryFacade.discoverRecordings();
    }

    @PostMapping("/api/video-jobs/{jobId}/recording")
    public ResponseEntity<VideoJobResponse> associateRecording(
            @PathVariable String jobId,
            @RequestBody RecordingSelectionRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A recording filename is required");
        }
        return ResponseEntity.ok(videoJobFacade.associateRecording(jobId, request.fileName()));
    }

    @PostMapping("/api/video-jobs/{jobId}/frames")
    public ResponseEntity<List<String>> extractFrames(
            @PathVariable String jobId,
            @RequestBody FrameExtractionRequest request) {
        if (jobId == null || !jobId.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A valid jobId is required");
        }
        if (request == null || request.timestampsSeconds() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Frame timestamps are required");
        }

        try {
            List<String> fileNames = frameExtractionFacade
                    .extractFrames(jobId, request.timestampsSeconds())
                    .stream()
                    .map(path -> path.getFileName().toString())
                    .toList();
            return ResponseEntity.ok(fileNames);
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage(), exception);
        } catch (IOException exception) {
            log.warn("Frame extraction failed for video job {}", jobId, exception);
            throw new ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "Frame extraction failed for this video job", exception);
        }
    }

    @PostMapping("/api/video-jobs/{jobId}/screen-samples")
    public ResponseEntity<ScreenSamplingResult> sampleScreens(@PathVariable String jobId) {
        if (jobId == null || !jobId.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A valid jobId is required");
        }
        try {
            return ResponseEntity.ok(screenSamplingFacade.sampleScreens(jobId));
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage(), exception);
        } catch (IOException exception) {
            log.warn("Screen sampling failed for video job {}", jobId, exception);
            throw new ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "Screen sampling failed for this video job", exception);
        }
    }

    @PostMapping("/api/video-jobs/{jobId}/screen-detection")
    public ResponseEntity<ScreenDetectionResult> detectScreens(@PathVariable String jobId) {
        if (jobId == null || !jobId.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A valid jobId is required");
        }
        try {
            return ResponseEntity.ok(screenDetectionFacade.detectScreens(jobId));
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage(), exception);
        } catch (IOException exception) {
            log.warn("Screen detection failed for video job {}", jobId, exception);
            throw new ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "Screen detection failed for this video job", exception);
        }
    }

    @PostMapping("/api/video-jobs/{jobId}/gameplay-segments")
    public ResponseEntity<GameplaySegmentResult> detectGameplaySegments(@PathVariable String jobId) {
        if (jobId == null || !jobId.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A valid jobId is required");
        }
        try {
            return ResponseEntity.ok(gameplaySegmentFacade.detectGameplaySegments(jobId));
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage(), exception);
        } catch (IOException exception) {
            log.warn("Gameplay segment detection failed for video job {}", jobId, exception);
            throw new ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "Gameplay segment detection failed for this video job",
                    exception);
        }
    }

    @PostMapping("/api/video-jobs/{jobId}/trim-gameplay-segments")
    public ResponseEntity<VideoTrimmingResult> trimGameplaySegments(@PathVariable String jobId) {
        if (jobId == null || !jobId.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A valid jobId is required");
        }
        try {
            return ResponseEntity.ok(videoTrimmingFacade.trimGameplaySegments(jobId));
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage(), exception);
        } catch (IOException exception) {
            log.warn("Gameplay segment trimming failed for video job {}", jobId, exception);
            throw new ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "Gameplay segment trimming failed for this video job",
                    exception);
        }
    }

    @PostMapping("/api/video-jobs/{jobId}/process")
    public ResponseEntity<ShortVideoRenderResult> processVideoJob(@PathVariable String jobId) {
        if (jobId == null || !jobId.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A valid jobId is required");
        }
        try {
            return ResponseEntity.ok(videoPipelineFacade.processJob(jobId));
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage(), exception);
        } catch (IOException exception) {
            log.warn("End-to-end video processing failed for video job {}", jobId, exception);
            throw new ResponseStatusException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "Video processing failed; inspect the job working files",
                    exception);
        }
    }

    @PostMapping("/video-request")
    public ResponseEntity<VideoJobResponse> receiveVideoRequest(@RequestBody VideoJobRequest request) {
        return ResponseEntity.accepted().body(videoJobFacade.receiveVideoRequest(request));
    }
}
