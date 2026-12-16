# Project Changes

## 2026-12-16 - Chess video job intake

- Added chess analysis DTOs for the PGN, important moments, and agent commentary.
- Updated `POST /video-request` to accept a `VideoJobRequest` and return a `VideoJobResponse` with HTTP `202 Accepted`.
- Added `VideoJobStatus` values: `RECEIVED`, `PROCESSING`, `READY_FOR_REVIEW`, and `FAILED`.
- Added job persistence under the configured `video.jobs.directory` (defaults to `jobs/`). The request is accepted only when its `jobId` is valid and unused; duplicate IDs return `409 Conflict`.
- A job is staged in a temporary directory with `request.json`, `chess-agent-response.json`, and an initial `status.json`. After all files are written, the directory is moved to `{video.jobs.directory}/{jobId}`. Failed staging is cleaned up.
- `status.json` records the job ID and status. `VideoJobRequest` no longer includes `recordingFile`; duplicate checks are by `jobId` only.
- Added logging and documentation for the persistence flow, plus tests for file creation, temporary-directory publication, and duplicate job IDs.
