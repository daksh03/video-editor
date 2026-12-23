# Project Changelog

## 2026-12-23 - Frame extraction facade

- Added `FrameExtractionFacade` and its implementation to extract PNG frames at caller-provided timestamps into an existing job's `frames/` directory.
- Validated job IDs, recording filenames, timestamp values, recording containment, and job-directory containment; ffmpeg execution is timeout-bounded.
- Added configurable `video.ffmpeg.path` and `video.ffmpeg.timeout-ms` properties.
