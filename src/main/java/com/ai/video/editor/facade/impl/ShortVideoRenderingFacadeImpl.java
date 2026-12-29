package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.ChessAgentResponse;
import com.ai.video.editor.dto.ChessAnalysis;
import com.ai.video.editor.dto.CommentaryData;
import com.ai.video.editor.dto.CommentaryItem;
import com.ai.video.editor.dto.ImportantMoment;
import com.ai.video.editor.dto.MoveTimestamp;
import com.ai.video.editor.dto.ShortVideoRenderResult;
import com.ai.video.editor.dto.VideoJobMetadata;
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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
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
    private final double momentContextBeforeSeconds;
    private final double momentContextAfterSeconds;

    public ShortVideoRenderingFacadeImpl(
            ObjectMapper objectMapper,
            @Value("${video.jobs.directory:jobs}") String jobsPath,
            @Value("${video.ffmpeg.path:ffmpeg}") String ffmpegPath,
            @Value("${video.rendering.ffmpeg-timeout-ms:900000}") long ffmpegTimeoutMs,
            @Value("${video.rendering.maximum-duration-seconds:180}") double maximumDurationSeconds,
            @Value("${video.rendering.tail-trim-seconds:15}") double tailTrimSeconds,
            @Value("${video.rendering.important-moments.context-before-seconds:6}")
            double momentContextBeforeSeconds,
            @Value("${video.rendering.important-moments.context-after-seconds:8}")
            double momentContextAfterSeconds) {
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
        if (!Double.isFinite(momentContextBeforeSeconds) || momentContextBeforeSeconds < 0
                || !Double.isFinite(momentContextAfterSeconds) || momentContextAfterSeconds < 0
                || momentContextBeforeSeconds + momentContextAfterSeconds <= 0
                || momentContextBeforeSeconds + momentContextAfterSeconds > maximumDurationSeconds) {
            throw new IllegalArgumentException(
                    "Important-moment context must be non-negative, non-zero, and fit within the maximum duration");
        }
        this.objectMapper = objectMapper;
        this.jobsDirectory = Path.of(jobsPath).toAbsolutePath().normalize();
        this.ffmpegPath = ffmpegPath;
        this.ffmpegTimeoutMs = ffmpegTimeoutMs;
        this.maximumDurationSeconds = maximumDurationSeconds;
        this.tailTrimSeconds = tailTrimSeconds;
        this.momentContextBeforeSeconds = momentContextBeforeSeconds;
        this.momentContextAfterSeconds = momentContextAfterSeconds;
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
        List<ImportantMoment> importantMoments = analysis.getImportantMoments();
        if (importantMoments == null || importantMoments.isEmpty()) {
            throw new IOException("Chess Agent analysis does not contain importantMoments; cannot select highlight clips");
        }

        CommentaryData commentary = chessResponse.getCommentary();
        double cleanedDurationSeconds = trimmingResult.durationSeconds();
        double sourceDurationSeconds = cleanedDurationSeconds > tailTrimSeconds
                ? cleanedDurationSeconds - tailTrimSeconds
                : cleanedDurationSeconds;
        if (!Double.isFinite(sourceDurationSeconds) || sourceDurationSeconds <= 0) {
            throw new IOException("No gameplay duration remains after the configured tail trim");
        }
        List<MoveTimestamp> estimatedMoveTimestamps = estimateMoveTimestamps(moves, cleanedDurationSeconds);
        List<ClipRange> selectedRanges =
                selectImportantMomentRanges(importantMoments, estimatedMoveTimestamps, sourceDurationSeconds);
        List<OutputClipRange> outputRanges = layoutOutputRanges(selectedRanges);
        double outputDurationSeconds = outputRanges.getLast().outputEndSeconds();

        Path momentDirectory = resolveOrCreateChildDirectory(workingDirectory, "important-moments");
        Path selectedVideo = momentDirectory.resolve("selected-moments.mp4");
        validateOutputTarget(selectedVideo, momentDirectory);
        writeClipManifest(momentDirectory, importantMoments.size(), outputRanges, outputDurationSeconds);
        extractAndConcatMomentClips(
                cleanedVideo, selectedVideo, momentDirectory, outputRanges, hasAudio(jobDirectory));

        List<MoveTimestamp> moveTimestamps = synchronizeMoves(
                estimatedMoveTimestamps, outputRanges, commentary, outputDurationSeconds);
        int commentaryCueCount = writeSubtitles(workingDirectory, commentary, moveTimestamps, outputDurationSeconds);
        writeMoveTimestamps(workingDirectory, moveTimestamps);

        Path outputVideo = outputDirectory.resolve(OUTPUT_FILE_NAME);
        validateOutputTarget(outputVideo, outputDirectory);
        render(selectedVideo, workingDirectory, outputVideo, 0, outputDurationSeconds);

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

    private List<MoveTimestamp> estimateMoveTimestamps(List<PgnMove> moves, double durationSeconds)
            throws IOException {
        if (!Double.isFinite(durationSeconds) || durationSeconds <= 0) {
            throw new IOException("Cleaned gameplay video has an invalid duration");
        }
        List<MoveTimestamp> timestamps = new ArrayList<>(moves.size());
        for (int index = 0; index < moves.size(); index++) {
            PgnMove move = moves.get(index);
            double timestamp = durationSeconds * ((index + 1.0) / (moves.size() + 1.0));
            timestamps.add(new MoveTimestamp(move.ply(), move.san(), timestamp, TIMESTAMP_SOURCE));
        }
        return List.copyOf(timestamps);
    }

    private List<ClipRange> selectImportantMomentRanges(
            List<ImportantMoment> importantMoments,
            List<MoveTimestamp> estimatedMoveTimestamps,
            double sourceDurationSeconds) throws IOException {
        if (importantMoments == null || importantMoments.isEmpty()) {
            throw new IOException("Chess Agent analysis does not contain importantMoments; cannot select highlight clips");
        }
        Map<Integer, MoveTimestamp> timestampsByPly = new LinkedHashMap<>();
        estimatedMoveTimestamps.forEach(move -> timestampsByPly.put(move.ply(), move));

        List<MomentCandidate> candidates = new ArrayList<>();
        for (ImportantMoment moment : importantMoments) {
            if (moment == null || moment.getPly() <= 0) {
                throw new IOException("Chess Agent importantMoments contains an invalid ply");
            }
            MoveTimestamp moveTimestamp = timestampsByPly.get(moment.getPly());
            if (moveTimestamp == null) {
                throw new IOException("Important-moment ply " + moment.getPly()
                        + " is not present in the Chess Agent PGN");
            }
            double momentTimestamp = moveTimestamp.timestampSeconds();
            if (momentTimestamp < 0 || momentTimestamp >= sourceDurationSeconds) {
                continue;
            }
            double clipStart = Math.max(0, momentTimestamp - momentContextBeforeSeconds);
            double clipEnd = Math.min(sourceDurationSeconds, momentTimestamp + momentContextAfterSeconds);
            if (clipEnd > clipStart) {
                candidates.add(new MomentCandidate(
                        moment, new ClipRange(clipStart, clipEnd, List.of(moment.getPly()))));
            }
        }
        if (candidates.isEmpty()) {
            throw new IOException(
                    "No Chess Agent important moments fall within the gameplay duration available for rendering");
        }

        candidates.sort(Comparator
                .comparingInt((MomentCandidate candidate) -> momentPriority(candidate.moment())).reversed()
                .thenComparing(Comparator.comparingDouble(
                        (MomentCandidate candidate) -> momentLoss(candidate.moment())).reversed())
                .thenComparingInt(candidate -> candidate.moment().getPly()));

        List<ClipRange> selectedRanges = new ArrayList<>();
        for (MomentCandidate candidate : candidates) {
            List<ClipRange> proposedRanges = new ArrayList<>(selectedRanges);
            proposedRanges.add(candidate.range());
            List<ClipRange> mergedRanges = mergeClipRanges(proposedRanges);
            if (totalDuration(mergedRanges) <= maximumDurationSeconds) {
                selectedRanges = mergedRanges;
            }
        }
        if (selectedRanges.isEmpty()) {
            throw new IOException("No important-moment clips fit within the configured maximum duration");
        }
        TreeSet<Integer> selectedPlies = new TreeSet<>();
        selectedRanges.forEach(range -> selectedPlies.addAll(range.importantMomentPlies()));
        log.info("Selected {} of {} important moments across {} chronological clips",
                selectedPlies.size(), importantMoments.size(), selectedRanges.size());
        return List.copyOf(selectedRanges);
    }

    private int momentPriority(ImportantMoment moment) {
        String classification = moment.getClassification() == null
                ? "" : moment.getClassification().toUpperCase(Locale.ROOT);
        return switch (classification) {
            case "CHECKMATE" -> 7;
            case "MISSED_MATE_ESCAPE" -> 6;
            case "MISSED_MATE" -> 5;
            case "BLUNDER" -> 4;
            case "MISTAKE" -> 3;
            case "FORCED_MATE" -> 2;
            case "INACCURACY" -> 1;
            default -> 0;
        };
    }

    private double momentLoss(ImportantMoment moment) {
        Double loss = moment.getLoss();
        return loss != null && Double.isFinite(loss) ? loss : -1;
    }

    private List<ClipRange> mergeClipRanges(List<ClipRange> ranges) {
        List<ClipRange> chronological = new ArrayList<>(ranges);
        chronological.sort(Comparator.comparingDouble(ClipRange::startSeconds));
        List<ClipRange> merged = new ArrayList<>();
        for (ClipRange next : chronological) {
            if (merged.isEmpty()) {
                merged.add(next);
                continue;
            }
            ClipRange current = merged.get(merged.size() - 1);
            if (next.startSeconds() <= current.endSeconds() + 0.000001) {
                TreeSet<Integer> plies = new TreeSet<>(current.importantMomentPlies());
                plies.addAll(next.importantMomentPlies());
                merged.set(merged.size() - 1,
                        new ClipRange(current.startSeconds(), Math.max(current.endSeconds(), next.endSeconds()),
                                List.copyOf(plies)));
            } else {
                merged.add(next);
            }
        }
        return merged;
    }

    private double totalDuration(List<ClipRange> ranges) {
        return ranges.stream().mapToDouble(ClipRange::durationSeconds).sum();
    }

    private List<OutputClipRange> layoutOutputRanges(List<ClipRange> ranges) throws IOException {
        if (ranges.isEmpty()) {
            throw new IOException("No important-moment clips were selected");
        }
        List<OutputClipRange> outputRanges = new ArrayList<>(ranges.size());
        double outputStart = 0;
        for (ClipRange range : ranges) {
            double outputEnd = outputStart + range.durationSeconds();
            outputRanges.add(new OutputClipRange(range, outputStart, outputEnd));
            outputStart = outputEnd;
        }
        return List.copyOf(outputRanges);
    }

    private boolean hasAudio(Path jobDirectory) throws IOException {
        Path metadataFile = jobDirectory.resolve("metadata.json");
        validateRegularFile(metadataFile, jobDirectory, "Saved video metadata was not found");
        VideoJobMetadata metadata = objectMapper.readValue(metadataFile.toFile(), VideoJobMetadata.class);
        return metadata != null
                && metadata.videoMetadata() != null
                && isPresent(metadata.videoMetadata().getAudioCodec());
    }

    private void writeClipManifest(
            Path momentDirectory,
            int submittedMomentCount,
            List<OutputClipRange> outputRanges,
            double durationSeconds) throws IOException {
        TreeSet<Integer> selectedPlies = new TreeSet<>();
        List<Map<String, Object>> clips = new ArrayList<>(outputRanges.size());
        for (OutputClipRange outputRange : outputRanges) {
            ClipRange sourceRange = outputRange.sourceRange();
            selectedPlies.addAll(sourceRange.importantMomentPlies());
            Map<String, Object> clip = new LinkedHashMap<>();
            clip.put("sourceStartSeconds", sourceRange.startSeconds());
            clip.put("sourceEndSeconds", sourceRange.endSeconds());
            clip.put("outputStartSeconds", outputRange.outputStartSeconds());
            clip.put("outputEndSeconds", outputRange.outputEndSeconds());
            clip.put("importantMomentPlies", sourceRange.importantMomentPlies());
            clips.add(clip);
        }
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("submittedImportantMomentCount", submittedMomentCount);
        manifest.put("selectedImportantMomentCount", selectedPlies.size());
        manifest.put("selectedImportantMomentPlies", List.copyOf(selectedPlies));
        manifest.put("durationSeconds", durationSeconds);
        manifest.put("clips", clips);

        Path target = momentDirectory.resolve("clip-manifest.json");
        validateOutputTarget(target, momentDirectory);
        Path temporaryFile = Files.createTempFile(momentDirectory, ".clip-manifest-", ".json");
        try {
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(temporaryFile.toFile(), manifest);
            moveAtomically(temporaryFile, target);
        } catch (IOException | RuntimeException exception) {
            try {
                Files.deleteIfExists(temporaryFile);
            } catch (IOException cleanupException) {
                exception.addSuppressed(cleanupException);
            }
            throw exception;
        }
    }

    private void extractAndConcatMomentClips(
            Path cleanedVideo,
            Path selectedVideo,
            Path momentDirectory,
            List<OutputClipRange> outputRanges,
            boolean includeAudio) throws IOException {
        Path processLog = momentDirectory.resolve("ffmpeg-process.log");
        validateOutputTarget(processLog, momentDirectory);
        Path temporaryOutput = Files.createTempFile(momentDirectory, ".selected-moments-", ".mp4");
        Process process = null;
        try {
            List<String> command = new ArrayList<>(List.of(
                    ffmpegPath, "-nostdin", "-hide_banner", "-loglevel", "error", "-y"));
            for (OutputClipRange outputRange : outputRanges) {
                ClipRange range = outputRange.sourceRange();
                command.addAll(List.of(
                        "-ss", Double.toString(range.startSeconds()),
                        "-t", Double.toString(range.durationSeconds()),
                        "-i", cleanedVideo.toString()));
            }
            command.addAll(List.of(
                    "-filter_complex", buildMomentConcatFilter(outputRanges.size(), includeAudio)));
            command.addAll(List.of("-map", "[vout]"));
            if (includeAudio) {
                command.addAll(List.of("-map", "[aout]", "-c:a", "aac", "-b:a", "192k"));
            }
            command.addAll(List.of(
                    "-c:v", "libx264", "-preset", "ultrafast", "-crf", "23",
                    "-pix_fmt", "yuv420p", "-movflags", "+faststart", temporaryOutput.toString()));

            process = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(processLog.toFile())
                    .start();
            boolean completed;
            try {
                completed = process.waitFor(ffmpegTimeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                destroyAndWait(process);
                throw new IOException("Interrupted while selecting important-moment clips", exception);
            }
            if (!completed) {
                destroyAndWait(process);
                throw new IOException("FFmpeg timed out while selecting important-moment clips; see " + processLog);
            }
            if (process.exitValue() != 0) {
                throw new IOException("FFmpeg failed while selecting important-moment clips; see " + processLog);
            }
            validateRegularFile(temporaryOutput, momentDirectory, "FFmpeg did not create the selected-moments video");
            if (Files.size(temporaryOutput) == 0) {
                throw new IOException("FFmpeg created an empty selected-moments video");
            }
            moveAtomically(temporaryOutput, selectedVideo);
            Files.deleteIfExists(processLog);
        } catch (IOException | RuntimeException exception) {
            if (process != null && process.isAlive()) {
                destroyAndWait(process);
            }
            try {
                Files.deleteIfExists(temporaryOutput);
            } catch (IOException cleanupException) {
                exception.addSuppressed(cleanupException);
            }
            throw exception;
        }
    }

    private String buildMomentConcatFilter(int clipCount, boolean includeAudio) {
        StringBuilder filter = new StringBuilder();
        for (int index = 0; index < clipCount; index++) {
            filter.append('[').append(index).append(":v:0]")
                    .append("setpts=PTS-STARTPTS[v").append(index).append("];");
            if (includeAudio) {
                filter.append('[').append(index).append(":a:0]")
                        .append("aresample=async=1:first_pts=0,asetpts=PTS-STARTPTS[a")
                        .append(index).append("];");
            }
        }
        for (int index = 0; index < clipCount; index++) {
            filter.append("[v").append(index).append(']');
            if (includeAudio) {
                filter.append("[a").append(index).append(']');
            }
        }
        return filter.append("concat=n=").append(clipCount)
                .append(":v=1:a=").append(includeAudio ? 1 : 0)
                .append("[vout]").append(includeAudio ? "[aout]" : "")
                .toString();
    }

    private List<MoveTimestamp> synchronizeMoves(
            List<MoveTimestamp> estimatedMoveTimestamps,
            List<OutputClipRange> outputRanges,
            CommentaryData commentary,
            double outputDurationSeconds) throws IOException {
        if (!Double.isFinite(outputDurationSeconds) || outputDurationSeconds <= 0) {
            throw new IOException("Selected important-moment video has an invalid duration");
        }
        boolean hasIntro = commentary != null && isPresent(commentary.getIntro());
        boolean hasOutro = commentary != null && isPresent(commentary.getOutro());
        double introDuration = hasIntro ? Math.min(5, outputDurationSeconds * 0.12) : 0;
        double outroDuration = hasOutro ? Math.min(5, outputDurationSeconds * 0.12) : 0;
        double contentStart = introDuration;
        double contentDuration = Math.max(0, outputDurationSeconds - introDuration - outroDuration);

        List<MoveTimestamp> timestamps = new ArrayList<>();
        for (MoveTimestamp move : estimatedMoveTimestamps) {
            for (OutputClipRange outputRange : outputRanges) {
                ClipRange sourceRange = outputRange.sourceRange();
                double sourceTimestamp = move.timestampSeconds();
                if (sourceTimestamp >= sourceRange.startSeconds()
                        && sourceTimestamp < sourceRange.endSeconds()) {
                    double outputTimestamp = outputRange.outputStartSeconds()
                            + sourceTimestamp - sourceRange.startSeconds();
                    double timestamp = contentStart
                            + contentDuration * outputTimestamp / outputDurationSeconds;
                    timestamps.add(new MoveTimestamp(
                            move.ply(), move.san(), timestamp, move.timestampSource()));
                    break;
                }
            }
        }

        Map<Integer, MoveTimestamp> selectedMovesByPly = new LinkedHashMap<>();
        timestamps.forEach(move -> selectedMovesByPly.put(move.ply(), move));
        if (commentary != null && commentary.getCommentary() != null) {
            for (CommentaryItem item : commentary.getCommentary()) {
                if (item == null || item.ply() <= 0 || !isPresent(item.text())) {
                    throw new IOException("Chess Agent commentary contains an invalid ply or empty text");
                }
                if (item.ply() > estimatedMoveTimestamps.size()) {
                    throw new IOException("Commentary ply " + item.ply()
                            + " is not present in the Chess Agent PGN");
                }
                if (!selectedMovesByPly.containsKey(item.ply())) {
                    continue;
                }
            }
        }
        return List.copyOf(timestamps);
    }

    private record ClipRange(double startSeconds, double endSeconds, List<Integer> importantMomentPlies) {
        private double durationSeconds() {
            return endSeconds - startSeconds;
        }
    }

    private record MomentCandidate(ImportantMoment moment, ClipRange range) {
    }

    private record OutputClipRange(
            ClipRange sourceRange, double outputStartSeconds, double outputEndSeconds) {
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
