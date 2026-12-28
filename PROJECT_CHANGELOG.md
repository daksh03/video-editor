# Project Changelog

## 2026-12-16 - Chess video job intake

- Added chess analysis DTOs for the PGN, important moments, and agent commentary.
- Updated `POST /video-request` to accept a `VideoJobRequest` and return a `VideoJobResponse` with HTTP `202 Accepted`.
- Added `VideoJobStatus` values: `WAITING_FOR_RECORDING`, `RECEIVED`, `PROCESSING`, `READY_FOR_REVIEW`, and `FAILED`.
- Added job persistence under the configured `video.jobs.directory` (defaults to `jobs/`). A repeated `jobId` with the same payload reuses the saved job and returns `202 Accepted`; a different payload returns `409 Conflict`.
- A job is staged in a temporary directory with `request.json`, `chess-agent-response.json`, and an initial `status.json`. After all files are written, the directory is moved to `{video.jobs.directory}/{jobId}`. Failed staging is cleaned up.
- `status.json` records the job ID and status. `VideoJobRequest` no longer includes `recordingFile`; duplicate checks are by `jobId` only.
- Added logging and documentation for the persistence flow, plus tests for file creation, temporary-directory publication, and idempotent/conflicting duplicate requests.
- Updated the commentary DTO to match the chess-agent contract (`intro`, `commentary`, optional `outro`) and added endpoint deserialization coverage.
- Added `VideoInspectionService` and `VideoMetadata` for ffprobe-based video/audio stream inspection; recording and ffprobe locations are configurable through application properties.

## 2026-12-23 - Frame extraction facade

- Added `FrameExtractionFacade` and its implementation to extract PNG frames at caller-provided timestamps into an existing job's `working/frames/` directory.
- Validated job IDs, recording filenames, timestamp values, recording containment, and job-directory containment; ffmpeg execution is timeout-bounded.
- Added configurable `video.ffmpeg.path` and `video.ffmpeg.timeout-ms` properties.
- Updated frame extraction to load the job-associated recording from `metadata.json` and store frames under `working/frames/`.
- Frame extraction also ensures the job's sibling `output/` directory exists.
- Added `POST /api/video-jobs/{jobId}/frames` to validate job IDs, extract requested timestamps, and return generated frame filenames.
- Added `POST /api/video-jobs/{jobId}/screen-samples` to sample the associated recording at the configured interval and maximum width, save a timestamp manifest, and return the sampling result.
- Made the screen sampling interval and maximum frame width configurable through `video.screen-sampling.interval-seconds` and `video.screen-sampling.max-frame-width`.
- Added Ollama vision classification and `POST /api/video-jobs/{jobId}/screen-detection`; sampled manifest frames are classified in configured batches and results are saved to `working/screen-detection.json`.
- Added one-time OpenCV native loading and chessboard classification before Ollama fallback for uncertain frames.
- Added confidence and detection source to frame classifications, OpenCV/Ollama counts to detection summaries, and configurable board detection settings.
- Upgraded OpenPnP OpenCV to 4.9.0-0 to support loading native libraries on ARM64.
- Replaced pixel-template matching with geometry-based 8x8 alternating-square detection, classifying clear non-matches as `OTHER_SCREEN` and reserving Ollama fallback for uncertain frames.
- Added partial-board evidence and contrast/sharpness checks so clipped or poor-quality frames remain `UNCERTAIN`.

## 2026-12-28 - Gameplay segment detection

- Added configurable gameplay-segment detection from the saved screen timeline, merging short classification gaps, filtering isolated/short detections, and saving results to `working/gameplay-segments.json`.
- Added `POST /api/video-jobs/{jobId}/gameplay-segments` to return the detected gameplay intervals.

## 2026-12-28 - Automatic gameplay segment trimming

- Added FFmpeg-backed trimming of detected gameplay segments from the job's selected original recording, with configurable before/after padding and the existing FFmpeg path/timeout settings.
- Saved encoded clips and a JSON manifest with each clip's filename and actual padded time range under `working/trimmed-segments/`; the source recording is read-only.
- Added `POST /api/video-jobs/{jobId}/trim-gameplay-segments`. No merging, subtitles, or final rendering is performed.
