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

## 2026-12-28 - Ollama classification batch recovery

- Ollama vision batches with invalid or incomplete results are retried one image at a time; frames that still fail or return invalid results are preserved as `UNCERTAIN` with source `OLLAMA`.
- Screen detection validates Ollama frame identities, retries invalid responses individually, and ensures each sampled frame has one final classification while preserving OpenCV results.
- 
## 2026-12-28 - Faster gameplay clip encoding

- Added the H.264 `ultrafast` preset and CRF 23, and switched audio to stream copy for gameplay trimming.
- Added a dedicated configurable trimming FFmpeg timeout, defaulting to 600000 ms, without changing timeouts for other FFmpeg operations.
- Ensured failed, timed-out, and interrupted trimming attempts remove incomplete temporary clips and log the segment timing and configured timeout.

## 2026-12-28 - Combined cleaned gameplay video

- Changed gameplay trimming to combine chronological padded gameplay ranges into one `cleaned-video.mp4` instead of producing separate segment clips.
- Excluded time ranges classified as `OTHER_SCREEN`, and updated the response and manifest to describe the single output file, its duration, and included gameplay-segment count.
- Return an explicit `NO_GAMEPLAY_SEGMENTS` or `NO_GAMEPLAY_CONTENT` status without invoking FFmpeg when no content remains; temporary output files are cleaned after success or failure.
- Re-encode source audio for the single-pass concat filter; retain the existing H.264 ultrafast/CRF 23 video settings and faststart output.

## 2026-12-28 - Targeted screen timeline refinement

- Kept the initial 10-second screen-sampling stage unchanged and added configurable targeted re-sampling around uncertain frames and `CHESS_GAME`/`OTHER_SCREEN` transitions.
- Classify refined frames through the existing OpenCV-first, Ollama-only-for-uncertain flow, merge them by timestamp into `working/screen-detection.json`, and log additional frame counts and classifications.
- Gameplay segment detection now terminates confirmed gameplay runs at uncertain classifications; cleaned-video trimming excludes both uncertain and `OTHER_SCREEN` intervals using the refined timeline.

## 2026-12-28 — Fix OpenCV Screen Classifier False Positives & Segment Splitting
- **`OpenCvScreenClassifier.java`**: Added multi-factor visual validation against the reference board image (`template.jpg`) using normalized grayscale template matching (`TM_CCOEFF_NORMED`) and HSV color histogram correlation (`HISTCMP_CORREL`). An 8x8 checkerboard pattern alone can no longer classify a frame as `CHESS_GAME`; unverified matches fall back to `UNCERTAIN` for Ollama review.
- **`ScreenDetectionFacadeImpl.java`**: Extended `findRefinementTimestamps()` to periodically probe inside long continuous `CHESS_GAME` stretches (in addition to boundaries and `UNCERTAIN` frames) so extended false-positive regions can be discovered.
- **`GameplaySegmentFacadeImpl.java`**: Updated `buildSegments()` so both `OTHER_SCREEN` and `UNCERTAIN` frames close and split active gameplay segments.

## 2026-12-28 — Improve Ollama Classification Reliability in Screen Detection
- **`OllamaVisionFacadeImpl.java`**: Replaced strict enum parsing with a tolerant `parseClassificationLabel()` helper that logs and defaults invalid/unsupported labels (e.g., `UNCERTAN`) to `UNCERTAIN`. Preserved valid results from partial batches, limited individual retries to one attempt per missing frame, and ensured unresolved frames remain `UNCERTAIN` without blocking screen detection.

## 2026-12-28 — Gate Ollama Fallback Behind Config & Increase Refinement Interval
- **`ScreenDetectionFacadeImpl.java`**: Added `video.ollama.enabled` (default `false`) to skip all Ollama calls and preserve unresolved OpenCV frames as `UNCERTAIN` when disabled. Removed redundant individual retry logic in `classifyOllamaBatch()` since `OllamaVisionFacadeImpl` already handles single-attempt retries. Updated default refinement interval from `1` second to `5` seconds while keeping periodic probes inside long gameplay segments.
- **`application.properties`**: Set `video.ollama.enabled=false` and `video.screen-detection.refinement-interval-seconds=5`.

## 2026-12-28 — Improve OpenCV OTHER_SCREEN Detection & Supporting Evidence
- **`OpenCvScreenClassifier.java`**: Kept 8x8 board geometry as the primary signal and required at least one supporting check (`template` or `hist`) to accept `CHESS_GAME` so valid gameplay frames with piece movement or highlights remain accepted. Classified high-grid frames where both `template` (< 0.15) and `hist` (< 0.25) are very low as `OTHER_SCREEN`, and kept borderline failures as `UNCERTAIN` with diagnostic reasons.

## 2026-12-28 — End-to-End Vertical Chess Video Pipeline
- Gameplay interval generation now includes every `CHESS_GAME` classification, excludes `UNCERTAIN` and `OTHER_SCREEN`, clips ranges to the selected recording duration, and no longer drops brief gameplay detections based on minimum-frame or minimum-duration thresholds.
- Added `POST /api/video-jobs/{jobId}/process` to reuse valid saved screen samples/classifications where present, then run segmentation, gameplay trimming, move/commentary synchronization, subtitle creation, and final rendering in sequence. Job status advances through `PROCESSING` to `READY_FOR_REVIEW` or `FAILED`; intermediate work is retained on failures.
- Added a local FFmpeg final renderer that preserves the cleaned video's audio, fits the source frame over a blurred 9:16 background (without cropping the chessboard), burns intro/commentary/outro captions from one `working/commentary.ass` file, and writes `output/final-short.mp4`.
- Added `working/move-timestamps.json` using PGN SAN/ply data and made commentary cues follow their corresponding PGN plies. This repository has no chess move timestamp detector and the Chess Agent response contains no move times, so the current timeline is an explicitly labeled linear estimate (`LINEAR_PGN_PLY_ESTIMATE`), not exact observed move timing.
- Added `video.rendering.ffmpeg-timeout-ms` (default 900000 ms). The original OBS recording remains read-only.

## 2026-12-29 — Bound Final Shorts to YouTube Duration
- Final rendering now uses a configurable maximum duration capped at YouTube Shorts' 180-second limit, taking the closing portion of longer cleaned games so the finish remains visible.
- PGN ply estimates and their commentary cues are translated to the selected final clip timeline; the intro/outro are limited to five seconds each.
- Added a per-job pipeline lock and recovery from stale `PROCESSING` status after an interrupted render.

## 2026-12-29 — Refine Final Short Styling and Tail Trim
- Moved the shared ASS subtitle style to top-centre with a 190-pixel top margin and updated it to bold 56-pixel Avenir Next Demi Bold, white text, dark outline, and subtle shadow.
- Final rendering now keeps the cleaned video's beginning and excludes the configured final 15 seconds before applying the existing 180-second maximum. For cleaned videos no longer than the tail-trim setting, the full available duration is retained to avoid a zero/negative render length.
- Move timestamps and all subtitle cues are bounded to the resulting final clip duration.

## 2026-12-29 — Allow Reprocessing Completed Video Jobs
- `VideoPipelineFacadeImpl.processLocked()` now accepts `READY_FOR_REVIEW` jobs for reprocessing while retaining the existing recording association and saved screen-detection results. It continues to update status through `PROCESSING` to `READY_FOR_REVIEW` on success and uses the existing failure handling.

## 2026-12-29 — Select Important-Moment Highlights
- Final rendering now requires the existing Chess Agent `analysis.importantMoments` data, estimates each moment's source timestamp from the corresponding PGN ply, and selects clips by moment priority within the configured maximum duration.
- Added configurable six-second pre-moment and eight-second post-moment context, merged overlapping/adjacent ranges, and concatenated selected clips in chronological order with their original audio.
- Saves the selected-moment video and a clip manifest under `working/important-moments/`; rebases PGN move timestamps and commentary cues onto the resulting montage while retaining the existing intro/outro and vertical rendering.
- Empty, invalid, or unusable important-moment data now fails processing explicitly instead of producing an arbitrary-duration clip. The existing final 15-second tail trim remains applied to the eligible source duration.

## 2026-12-29 — Preserve Endgame Highlights and Commentary Timing
- Important-moment selection now uses the full cleaned gameplay duration, including endgame and checkmate moments; the global 15-second tail trim setting was removed from rendering.
- Move and commentary timestamps now use their exact concatenated montage positions without shifting or scaling around intro/outro subtitle overlays.
- Added explicit high priority for `BRILLIANT` and related mate classifications, with a non-zero baseline for other important-moment classifications so valid moments are not accidentally relegated to lowest priority.