# Project Changelog

## 2026-12-23 - Frame extraction facade

- Added `FrameExtractionFacade` and its implementation to extract PNG frames at caller-provided timestamps into an existing job's `working/frames/` directory.
- Validated job IDs, recording filenames, timestamp values, recording containment, and job-directory containment; ffmpeg execution is timeout-bounded.
- Added configurable `video.ffmpeg.path` and `video.ffmpeg.timeout-ms` properties.
- Updated frame extraction to load the job-associated recording from `metadata.json` and store frames under `working/frames/`.
- Frame extraction also ensures the job's sibling `output/` directory exists.
- Added `POST /api/video-jobs/{jobId}/frames` to validate job IDs, extract requested timestamps, and return generated frame filenames.
- Added `POST /api/video-jobs/{jobId}/screen-samples` to sample the associated recording every 10 seconds at up to 480 pixels wide, save a timestamp manifest, and return the sampling result.
