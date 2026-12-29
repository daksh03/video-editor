package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.ChessAgentResponse;
import com.ai.video.editor.dto.ChessAnalysis;
import com.ai.video.editor.dto.CommentaryData;
import com.ai.video.editor.dto.CommentaryItem;
import com.ai.video.editor.dto.MoveTimestamp;
import com.ai.video.editor.dto.ShortVideoRenderResult;
import com.ai.video.editor.dto.VideoJobRequest;
import com.ai.video.editor.dto.VideoTrimmingResult;
import com.ai.video.editor.facade.ShortVideoRenderingFacade;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

@Service
@Slf4j
public class ShortVideoRenderingFacadeImpl implements ShortVideoRenderingFacade {
    private static final String OUTPUT_FILE_NAME = "final-short.mp4";
    private static final String TIMESTAMP_SOURCE = "LINEAR_PGN_PLY_ESTIMATE";
    private static final Pattern SAN_TOKEN = Pattern.compile(
            "^(?:O-O(?:-O)?|(?:[KQRBN])?[a-h]?[1-8]?x?[a-h][1-8](?:=[QRBN])?)[+#]?[!?]*$");

    private final ObjectMapper objectMapper;
    private final Path jobsDirectory;
    private final String ffmpegPath;
    private final long ffmpegTimeoutMs;
    private final double maximumDurationSeconds;
    private final double tailTrimSeconds;

    public ShortVideoRenderingFacadeImpl(
            ObjectMapper objectMapper,
            @Value("${video.jobs.directory:jobs}") String jobsPath,
            @Value("${video.ffmpeg.path:ffmpeg}") String ffmpegPath,
            @Value("${video.rendering.ffmpeg-timeout-ms:900000}") long ffmpegTimeoutMs,
            @Value("${video.rendering.maximum-duration-seconds:180}") double maximumDurationSeconds,
            @Value("${video.rendering.tail-trim-seconds:15}") double tailTrimSeconds) {
        if (ffmpegTimeoutMs <= 0) {
            throw new IllegalArgumentException("Video-rendering ffmpeg timeout must be greater than zero");
        }
        if (!Double.isFinite(maximumDurationSeconds)
                || maximumDurationSeconds <= 0 || maximumDurationSeconds > 180) {
            throw new IllegalArgumentException("YouTube Short maximum duration must be in (0, 180] seconds");
        }
        if (!Double.isFinite(tailTrimSeconds) || tailTrimSeconds < 0) {
            throw new IllegalArgumentException("Final gameplay tail trim must be finite and non-negative");
        }
        this.objectMapper = objectMapper;
        this.jobsDirectory = Path.of(jobsPath).toAbsolutePath().normalize();
        this.ffmpegPath = ffmpegPath;
        this.ffmpegTimeoutMs = ffmpegTimeoutMs;
        this.maximumDurationSeconds = maximumDurationSeconds;
        this.tailTrimSeconds = tailTrimSeconds;
    }

    @Override
    public ShortVideoRenderResult renderShort(String jobId, VideoTrimmingResult trimmingResult)
            throws IOException {
        validateJobId(jobId);
        if (trimmingResult == null
                || !jobId.equals(trimmingResult.jobId())
                || !"COMPLETED".equals(trimmingResult.status())
                || !"cleaned-video.mp4".equals(trimmingResult.outputFileName())
                || !Double.isFinite(trimmingResult.durationSeconds())
                || trimmingResult.durationSeconds() <= 0) {
            throw new IOException("A completed cleaned gameplay video is required before rendering");
        }

        Path jobDirectory = resolveJobDirectory(jobId);
        Path workingDirectory = resolveChildDirectory(jobDirectory, "working");
        Path trimmedDirectory = resolveChildDirectory(workingDirectory, "trimmed-segments");
        Path outputDirectory = resolveOrCreateChildDirectory(jobDirectory, "output");
        Path cleanedVideo = trimmedDirectory.resolve(trimmingResult.outputFileName());
        validateRegularFile(cleanedVideo, trimmedDirectory, "Cleaned gameplay video was not found");

        VideoJobRequest request = readRequest(jobDirectory, jobId);
        ChessAgentResponse chessResponse = request.getChessResponse();
        ChessAnalysis analysis = chessResponse.getAnalysis();
        if (analysis == null || analysis.getPgn() == null || analysis.getPgn().isBlank()) {
            throw new IOException("Chess Agent response does not contain a PGN");
        }
        List<PgnMove> moves = parsePgnMoves(analysis.getPgn());

        CommentaryData commentary = chessResponse.getCommentary();
        double cleanedDurationSeconds = trimmingResult.durationSeconds();
        double durationAfterTailTrim = cleanedDurationSeconds > tailTrimSeconds
                ? cleanedDurationSeconds - tailTrimSeconds
                : cleanedDurationSeconds;
        double clipStartSeconds = 0;
        double outputDurationSeconds = Math.min(maximumDurationSeconds, durationAfterTailTrim);
        if (!Double.isFinite(outputDurationSeconds) || outputDurationSeconds <= 0) {
            throw new IOException("Final video duration is invalid after tail trimming");
        }
        List<MoveTimestamp> moveTimestamps = synchronizeMoves(
                moves, commentary, cleanedDurationSeconds, clipStartSeconds, outputDurationSeconds);
        int commentaryCueCount = writeSubtitles(
                workingDirectory, commentary, moveTimestamps, outputDurationSeconds);
        writeMoveTimestamps(workingDirectory, moveTimestamps);

        Path outputVideo = outputDirectory.resolve(OUTPUT_FILE_NAME);
        validateOutputTarget(outputVideo, outputDirectory);
        render(cleanedVideo, workingDirectory, outputVideo, clipStartSeconds, outputDurationSeconds);

        log.info("Rendered final vertical Short for job {} with {} PGN plies and {} commentary cues",
                jobId, moveTimestamps.size(), commentaryCueCount);
        return new ShortVideoRenderResult(
                jobId,
                "COMPLETED",
                OUTPUT_FILE_NAME,
                outputDurationSeconds,
                moveTimestamps.size(),
                commentaryCueCount,
                TIMESTAMP_SOURCE);
    }

    private VideoJobRequest readRequest(Path jobDirectory, String jobId) throws IOException {
        Path requestFile = jobDirectory.resolve("request.json");
        if (!Files.isRegularFile(requestFile, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(requestFile)) {
            throw new IOException("Saved video-job request was not found");
        }
        VideoJobRequest request = objectMapper.readValue(requestFile.toFile(), VideoJobRequest.class);
        if (request == null || !jobId.equals(request.getJobId()) || request.getChessResponse() == null) {
            throw new IOException("Saved video-job request does not contain the Chess Agent response");
        }
        return request;
    }

    private List<PgnMove> parsePgnMoves(String pgn) throws IOException {
        String body = pgn.replaceAll("(?m)^\\s*\\[[^\\r\\n]*]\\s*$", " ");
        StringBuilder cleaned = new StringBuilder(body.length());
        int braceDepth = 0;
        int variationDepth = 0;
        boolean lineComment = false;
        for (int index = 0; index < body.length(); index++) {
            char current = body.charAt(index);
            if (lineComment) {
                if (current == '\n' || current == '\r') {
                    lineComment = false;
                    cleaned.append(' ');
                }
                continue;
            }
            if (braceDepth > 0) {
                if (current == '{') {
                    braceDepth++;
                } else if (current == '}') {
                    braceDepth--;
                }
                continue;
            }
            if (variationDepth > 0) {
                if (current == '(') {
                    variationDepth++;
                } else if (current == ')') {
                    variationDepth--;
                }
                continue;
            }
            if (current == '{') {
                braceDepth = 1;
            } else if (current == '(') {
                variationDepth = 1;
            } else if (current == ';') {
                lineComment = true;
            } else {
                cleaned.append(current);
            }
        }

        List<PgnMove> moves = new ArrayList<>();
        for (String token : cleaned.toString().replaceAll("\\$\\d+", " ").split("\\s+")) {
            String san = token.replaceFirst("^\\d+\\.(?:\\.\\.)?", "");
            if (san.isBlank() || "e.p.".equalsIgnoreCase(san)
                    || "1-0".equals(san) || "0-1".equals(san)
                    || "1/2-1/2".equals(san) || "*".equals(san)) {
                continue;
            }
            if (!SAN_TOKEN.matcher(san).matches()) {
                throw new IOException("Chess Agent PGN contains an unrecognized move token: " + san);
            }
            moves.add(new PgnMove(moves.size() + 1, san));
        }
        if (moves.isEmpty()) {
            throw new IOException("Chess Agent PGN does not contain any parseable moves");
        }
        return List.copyOf(moves);
    }

    private List<MoveTimestamp> synchronizeMoves(
            List<PgnMove> moves,
            CommentaryData commentary,
            double cleanedDurationSeconds,
            double clipStartSeconds,
            double outputDurationSeconds) throws IOException {
        if (!Double.isFinite(cleanedDurationSeconds) || cleanedDurationSeconds <= 0
                || !Double.isFinite(outputDurationSeconds) || outputDurationSeconds <= 0) {
            throw new IOException("Cleaned gameplay video has an invalid duration");
        }
        boolean hasIntro = commentary != null && isPresent(commentary.getIntro());
        boolean hasOutro = commentary != null && isPresent(commentary.getOutro());
        double introDuration = hasIntro ? Math.min(5, outputDurationSeconds * 0.12) : 0;
        double outroDuration = hasOutro ? Math.min(5, outputDurationSeconds * 0.12) : 0;
        double contentStart = introDuration;
        double contentDuration = Math.max(0, outputDurationSeconds - introDuration - outroDuration);

        List<MoveTimestamp> timestamps = new ArrayList<>(moves.size());
        for (int index = 0; index < moves.size(); index++) {
            PgnMove move = moves.get(index);
            double cleanedTimestamp = cleanedDurationSeconds
                    * ((index + 1.0) / (moves.size() + 1.0));
            if (cleanedTimestamp < clipStartSeconds
                    || cleanedTimestamp >= clipStartSeconds + outputDurationSeconds) {
                continue;
            }
            double clipProgress = (cleanedTimestamp - clipStartSeconds) / outputDurationSeconds;
            double timestamp = contentStart + contentDuration * clipProgress;
            timestamps.add(new MoveTimestamp(move.ply(), move.san(), timestamp, TIMESTAMP_SOURCE));
        }

        if (commentary != null && commentary.getCommentary() != null) {
            for (CommentaryItem item : commentary.getCommentary()) {
                if (item == null || item.ply() <= 0 || !isPresent(item.text())) {
                    throw new IOException("Chess Agent commentary contains an invalid ply or empty text");
                }
                if (item.ply() > moves.size()) {
                    throw new IOException("Commentary ply " + item.ply()
                            + " is not present in the Chess Agent PGN");
                }
            }
        }
        return List.copyOf(timestamps);
    }

    private int writeSubtitles(
            Path workingDirectory,
            CommentaryData commentary,
            List<MoveTimestamp> moveTimestamps,
            double durationSeconds) throws IOException {
        double introDuration = commentary != null && isPresent(commentary.getIntro())
                ? Math.min(5, durationSeconds * 0.12) : 0;
        double outroDuration = commentary != null && isPresent(commentary.getOutro())
                ? Math.min(5, durationSeconds * 0.12) : 0;
        double outroStart = durationSeconds - outroDuration;
        Map<Integer, MoveTimestamp> movesByPly = new LinkedHashMap<>();
        moveTimestamps.forEach(move -> movesByPly.put(move.ply(), move));

        StringBuilder ass = new StringBuilder()
                .append("[Script Info]\n")
                .append("Title: Video Editor commentary\n")
                .append("ScriptType: v4.00+\n")
                .append("WrapStyle: 0\n")
                .append("ScaledBorderAndShadow: yes\n")
                .append("PlayResX: 1080\n")
                .append("PlayResY: 1920\n\n")
                .append("[V4+ Styles]\n")
                .append("Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, ")
                .append("Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, ")
                .append("Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n")
                .append("Style: Default,Avenir Next Demi Bold,56,&H00FFFFFF,&H000000FF,&H00101010,&H60000000,")
                .append("-1,0,0,0,100,100,0,0,1,3,1.5,8,70,70,190,1\n\n")
                .append("[Events]\n")
                .append("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n");

        if (commentary != null && isPresent(commentary.getIntro())) {
            addDialogue(ass, 0, introDuration, commentary.getIntro());
        }

        List<CommentaryItem> items = commentary == null || commentary.getCommentary() == null
                ? List.of()
                : commentary.getCommentary();
        Map<Integer, List<String>> textByPly = new LinkedHashMap<>();
        for (CommentaryItem item : items) {
            if (!movesByPly.containsKey(item.ply())) {
                continue;
            }
            textByPly.computeIfAbsent(item.ply(), ignored -> new ArrayList<>()).add(item.text());
        }
        List<Integer> plies = textByPly.keySet().stream()
                .sorted(java.util.Comparator.comparingDouble(ply -> movesByPly.get(ply).timestampSeconds()))
                .toList();
        int cueCount = 0;
        for (int index = 0; index < plies.size(); index++) {
            int ply = plies.get(index);
            double start = movesByPly.get(ply).timestampSeconds();
            double nextStart = index + 1 < plies.size()
                    ? movesByPly.get(plies.get(index + 1)).timestampSeconds()
                    : outroStart;
            double end = Math.min(outroStart, Math.min(start + 4.5, nextStart));
            if (end <= start) {
                continue;
            }
            addDialogue(ass, start, end, String.join("\n", textByPly.get(ply)));
            cueCount++;
        }

        if (commentary != null && isPresent(commentary.getOutro())) {
            addDialogue(ass, outroStart, durationSeconds, commentary.getOutro());
        }

        Path subtitlesFile = workingDirectory.resolve("commentary.ass");
        writeAtomically(subtitlesFile, ass.toString());
        return cueCount;
    }

    private void writeMoveTimestamps(Path workingDirectory, List<MoveTimestamp> timestamps) throws IOException {
        Path target = workingDirectory.resolve("move-timestamps.json");
        Path temporaryFile = Files.createTempFile(workingDirectory, ".move-timestamps-", ".json");
        try {
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(temporaryFile.toFile(), timestamps);
            moveAtomically(temporaryFile, target);
        } finally {
            Files.deleteIfExists(temporaryFile);
        }
    }

    private void writeAtomically(Path target, String content) throws IOException {
        Path parent = target.getParent();
        Path temporaryFile = Files.createTempFile(parent, ".subtitle-", ".ass");
        try {
            Files.writeString(temporaryFile, content, StandardCharsets.UTF_8);
            moveAtomically(temporaryFile, target);
        } finally {
            Files.deleteIfExists(temporaryFile);
        }
    }

    private void moveAtomically(Path source, Path target) throws IOException {
        if (Files.isSymbolicLink(target)
                || Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Generated pipeline artifact path must be a regular file");
        }
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void addDialogue(StringBuilder ass, double start, double end, String text) {
        if (end <= start) {
            return;
        }
        String safeText = text.replace("\\", "\\\\")
                .replace("{", "\\{")
                .replace("}", "\\}")
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .replace("\n", "\\N");
        ass.append("Dialogue: 0,")
                .append(formatAssTime(start)).append(',')
                .append(formatAssTime(end))
                .append(",Default,,0,0,0,,")
                .append(safeText).append('\n');
    }

    private String formatAssTime(double seconds) {
        long centiseconds = Math.max(0, Math.round(seconds * 100));
        long hours = centiseconds / 360_000;
        long minutes = centiseconds / 6_000 % 60;
        long remainingSeconds = centiseconds / 100 % 60;
        long fractional = centiseconds % 100;
        return String.format(Locale.ROOT, "%d:%02d:%02d.%02d",
                hours, minutes, remainingSeconds, fractional);
    }

    private void render(
            Path cleanedVideo,
            Path workingDirectory,
            Path outputVideo,
            double clipStartSeconds,
            double outputDurationSeconds) throws IOException {
        Path outputDirectory = outputVideo.getParent();
        Path temporaryVideo = Files.createTempFile(outputDirectory, ".final-short-", ".mp4");
        Path processLog = outputDirectory.resolve("final-short-ffmpeg.log");
        if (Files.isSymbolicLink(processLog)
                || Files.exists(processLog, LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(processLog, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("FFmpeg log path must be a regular file inside the output directory");
        }

        String filter = "[0:v]split=2[backgroundSource][foregroundSource];"
                + "[backgroundSource]scale=1080:1920:force_original_aspect_ratio=increase,"
                + "crop=1080:1920,boxblur=20:10[background];"
                + "[foregroundSource]scale=1080:1920:force_original_aspect_ratio=decrease,"
                + "setsar=1[foreground];"
                + "[background][foreground]overlay=(W-w)/2:(H-h)/2,"
                + "subtitles=filename=commentary.ass[vout]";
        List<String> command = List.of(
                ffmpegPath,
                "-nostdin",
                "-hide_banner",
                "-loglevel", "error",
                "-y",
                "-ss", Double.toString(clipStartSeconds),
                "-i", cleanedVideo.toString(),
                "-t", Double.toString(outputDurationSeconds),
                "-filter_complex", filter,
                "-map", "[vout]",
                "-map", "0:a?",
                "-c:v", "libx264",
                "-preset", "ultrafast",
                "-crf", "23",
                "-pix_fmt", "yuv420p",
                "-r", "30",
                "-c:a", "aac",
                "-b:a", "192k",
                "-movflags", "+faststart",
                temporaryVideo.toString());
        try {
            Process process = new ProcessBuilder(command)
                    .directory(workingDirectory.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(processLog.toFile())
                    .start();
            try {
                if (!process.waitFor(ffmpegTimeoutMs, TimeUnit.MILLISECONDS)) {
                    destroyAndWait(process);
                    throw new IOException("ffmpeg timed out after " + ffmpegTimeoutMs + " ms");
                }
            } catch (InterruptedException exception) {
                destroyAndWait(process);
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for final video rendering", exception);
            }

            if (process.exitValue() != 0 || Files.size(temporaryVideo) == 0) {
                log.warn("FFmpeg failed to render the vertical Short for {}", cleanedVideo.getFileName());
                throw new IOException("ffmpeg could not render the final vertical Short; see "
                        + processLog.getFileName());
            }
            moveAtomically(temporaryVideo, outputVideo);
            Files.deleteIfExists(processLog);
        } finally {
            Files.deleteIfExists(temporaryVideo);
        }
    }

    private void destroyAndWait(Process process) {
        process.destroyForcibly();
        boolean interrupted = false;
        while (process.isAlive()) {
            try {
                process.waitFor();
            } catch (InterruptedException exception) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private Path resolveJobDirectory(String jobId) throws IOException {
        Path realJobsDirectory = jobsDirectory.toRealPath();
        Path candidate = jobsDirectory.resolve(jobId).normalize();
        if (!candidate.startsWith(jobsDirectory) || !Files.isDirectory(candidate)) {
            throw new IOException("Video job was not found");
        }
        Path realJobDirectory = candidate.toRealPath();
        if (!realJobDirectory.startsWith(realJobsDirectory)) {
            throw new IOException("Video job directory must be inside the configured jobs directory");
        }
        return realJobDirectory;
    }

    private Path resolveChildDirectory(Path parent, String name) throws IOException {
        Path directory = parent.resolve(name);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(directory)) {
            throw new IOException("Video job " + name + " directory was not found");
        }
        Path realDirectory = directory.toRealPath();
        if (!realDirectory.startsWith(parent)) {
            throw new IOException("Video job " + name + " directory is outside its parent");
        }
        return realDirectory;
    }

    private Path resolveOrCreateChildDirectory(Path parent, String name) throws IOException {
        Path directory = parent.resolve(name);
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(directory);
        }
        return resolveChildDirectory(parent, name);
    }

    private void validateRegularFile(Path file, Path parent, String missingMessage) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) {
            throw new IOException(missingMessage);
        }
        if (!file.toRealPath().startsWith(parent)) {
            throw new IOException("Video pipeline input is outside its expected directory");
        }
    }

    private void validateOutputTarget(Path target, Path parent) throws IOException {
        if (Files.isSymbolicLink(target)
                || Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Final video path must be a regular file inside the job output directory");
        }
        if (!target.normalize().startsWith(parent)) {
            throw new IOException("Final video path is outside the job output directory");
        }
    }

    private boolean isPresent(String value) {
        return value != null && !value.isBlank();
    }

    private void validateJobId(String jobId) {
        if (jobId == null || !jobId.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new IllegalArgumentException("A valid jobId is required");
        }
    }

    private record PgnMove(int ply, String san) {
    }
}
