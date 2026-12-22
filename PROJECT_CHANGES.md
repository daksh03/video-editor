# Project Changes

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
