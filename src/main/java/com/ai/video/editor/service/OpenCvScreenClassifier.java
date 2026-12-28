package com.ai.video.editor.service;

import com.ai.video.editor.dto.ScreenFrameClassification;
import com.ai.video.editor.dto.ScreenFrameImage;
import lombok.extern.slf4j.Slf4j;
import org.opencv.core.Core;
import org.opencv.core.Mat;
import org.opencv.core.MatOfByte;
import org.opencv.core.MatOfFloat;
import org.opencv.core.MatOfInt;
import org.opencv.core.Rect;
import org.opencv.core.Size;
import org.opencv.imgcodecs.Imgcodecs;
import org.opencv.imgproc.Imgproc;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

@Service
@Slf4j
public class OpenCvScreenClassifier {
    private static final int ANALYSIS_WIDTH = 240;
    private static final int MIN_ANALYSIS_DIMENSION = 100;
    private static final int SQUARES_PER_SIDE = 8;
    private static final int TEMPLATE_COMPARISON_SIZE = 64;

    private final boolean enabled;
    private final double boardAspectRatio;
    private final Mat referenceGray;
    private final Mat referenceHistogram;
    private final double positiveConfidenceThreshold;
    private final double negativeConfidenceThreshold;
    private final double minimumBoardScale;
    private final double maximumBoardScale;
    private final double boardScaleStep;
    private final double minimumImageContrast;
    private final double minimumImageSharpness;
    private final double partialBoardConfidenceThreshold;
    private final double minimumTemplateMatchScore;
    private final double minimumHistogramCorrelation;

    public OpenCvScreenClassifier(
            ResourceLoader resourceLoader,
            @Value("${video.screen-detection.opencv.enabled:true}") boolean enabled,
            @Value("${video.screen-detection.opencv.template-path:classpath:templates/template.jpg}")
            String boardReferencePath,
            @Value("${video.screen-detection.opencv.confidence-threshold:0.85}")
            double positiveConfidenceThreshold,
            @Value("${video.screen-detection.opencv.negative-confidence-threshold:0.35}")
            double negativeConfidenceThreshold,
            @Value("${video.screen-detection.opencv.minimum-board-scale:0.20}")
            double minimumBoardScale,
            @Value("${video.screen-detection.opencv.maximum-board-scale:0.98}")
            double maximumBoardScale,
            @Value("${video.screen-detection.opencv.board-scale-step:0.05}")
            double boardScaleStep,
            @Value("${video.screen-detection.opencv.minimum-image-contrast:10}")
            double minimumImageContrast,
            @Value("${video.screen-detection.opencv.minimum-image-sharpness:8}")
            double minimumImageSharpness,
            @Value("${video.screen-detection.opencv.partial-board-confidence-threshold:0.60}")
            double partialBoardConfidenceThreshold,
            @Value("${video.screen-detection.opencv.minimum-template-match-score:0.45}")
            double minimumTemplateMatchScore,
            @Value("${video.screen-detection.opencv.minimum-histogram-correlation:0.55}")
            double minimumHistogramCorrelation) {
        validateConfiguration(
                positiveConfidenceThreshold,
                negativeConfidenceThreshold,
                minimumBoardScale,
                maximumBoardScale,
                boardScaleStep,
                minimumImageContrast,
                minimumImageSharpness,
                partialBoardConfidenceThreshold,
                minimumTemplateMatchScore,
                minimumHistogramCorrelation);
        this.enabled = enabled;
        this.positiveConfidenceThreshold = positiveConfidenceThreshold;
        this.negativeConfidenceThreshold = negativeConfidenceThreshold;
        this.minimumBoardScale = minimumBoardScale;
        this.maximumBoardScale = maximumBoardScale;
        this.boardScaleStep = boardScaleStep;
        this.minimumImageContrast = minimumImageContrast;
        this.minimumImageSharpness = minimumImageSharpness;
        this.partialBoardConfidenceThreshold = partialBoardConfidenceThreshold;
        this.minimumTemplateMatchScore = minimumTemplateMatchScore;
        this.minimumHistogramCorrelation = minimumHistogramCorrelation;

        if (enabled) {
            ReferenceData reference = loadBoardReference(resourceLoader, boardReferencePath);
            this.boardAspectRatio = reference.aspectRatio();
            this.referenceGray = reference.normalizedGray();
            this.referenceHistogram = reference.hsvHistogram();
        } else {
            this.boardAspectRatio = 1.0;
            this.referenceGray = null;
            this.referenceHistogram = null;
        }
        log.info("OpenCV screen classifier enabled: {}, confidence thresholds: {} / {}, "
                        + "template min: {}, hist min: {}",
                enabled, positiveConfidenceThreshold, negativeConfidenceThreshold,
                minimumTemplateMatchScore, minimumHistogramCorrelation);
    }

    public ScreenFrameClassification classify(ScreenFrameImage frame) throws IOException {
        if (frame == null || frame.imageBytes() == null || frame.imageBytes().length == 0) {
            throw new IllegalArgumentException("A sampled frame image is required");
        }
        if (!enabled) {
            return result(frame, ScreenFrameClassification.Classification.UNCERTAIN,
                    null, "OpenCV board detection is disabled");
        }

        MatOfByte encodedFrame = new MatOfByte(frame.imageBytes());
        Mat colorFrame = Imgcodecs.imdecode(encodedFrame, Imgcodecs.IMREAD_COLOR);
        encodedFrame.release();
        if (colorFrame.empty()) {
            colorFrame.release();
            throw new IOException("OpenCV could not decode sampled frame " + frame.fileName());
        }

        Mat resizedColorFrame = new Mat();
        Mat grayFrame = new Mat();
        try {
            if (colorFrame.cols() > ANALYSIS_WIDTH) {
                double ratio = (double) ANALYSIS_WIDTH / colorFrame.cols();
                Imgproc.resize(colorFrame, resizedColorFrame,
                        new Size(ANALYSIS_WIDTH, Math.max(1, Math.round(colorFrame.rows() * ratio))));
            } else {
                colorFrame.copyTo(resizedColorFrame);
            }
            Imgproc.cvtColor(resizedColorFrame, grayFrame, Imgproc.COLOR_BGR2GRAY);

            if (grayFrame.cols() < MIN_ANALYSIS_DIMENSION
                    || grayFrame.rows() < MIN_ANALYSIS_DIMENSION) {
                return result(frame, ScreenFrameClassification.Classification.UNCERTAIN,
                        null, "Frame resolution is too low to reliably inspect a chessboard");
            }

            byte[] pixels = new byte[(int) (grayFrame.total() * grayFrame.channels())];
            grayFrame.get(0, 0, pixels);
            double imageContrast = calculateImageContrast(pixels);
            double imageSharpness = calculateImageSharpness(
                    pixels, grayFrame.cols(), grayFrame.rows());
            if (imageContrast < minimumImageContrast || imageSharpness < minimumImageSharpness) {
                return result(frame, ScreenFrameClassification.Classification.UNCERTAIN,
                        null, "Frame image quality is too low for reliable board detection");
            }

            Detection detection = findBestBoard(pixels, grayFrame.cols(), grayFrame.rows());
            if (detection.confidence() >= positiveConfidenceThreshold) {
                VisualValidation validation = validateBoardAppearance(
                        grayFrame, resizedColorFrame, detection);
                boolean templatePassed = validation.templateScore() >= minimumTemplateMatchScore;
                boolean histPassed = validation.histogramScore() >= minimumHistogramCorrelation;

                if (templatePassed || histPassed) {
                    double supportingBonus = (templatePassed ? 0.05 * validation.templateScore() : 0.0)
                            + (histPassed ? 0.05 * validation.histogramScore() : 0.0);
                    double combinedConfidence = Math.min(1.0,
                            0.90 * detection.confidence() + supportingBonus);
                    String reason = String.format(
                            "8x8 chessboard geometry detected (grid=%.2f [PASS], template=%.2f [%s], hist=%.2f [%s])",
                            detection.confidence(),
                            validation.templateScore(), templatePassed ? "PASS" : "SKIP",
                            validation.histogramScore(), histPassed ? "PASS" : "SKIP");
                    log.info("Frame {} -> CHESS_GAME: {}", frame.fileName(), reason);
                    return result(frame, ScreenFrameClassification.Classification.CHESS_GAME,
                            combinedConfidence, reason);
                }

                // Grid matched, but BOTH template and color histogram failed
                if (validation.templateScore() < 0.15 && validation.histogramScore() < 0.25) {
                    String reason = String.format(
                            "Grid-like pattern rejected as non-chess screen (grid=%.2f, template=%.2f [LOW], hist=%.2f [LOW])",
                            detection.confidence(),
                            validation.templateScore(),
                            validation.histogramScore());
                    log.info("Frame {} -> OTHER_SCREEN: {}", frame.fileName(), reason);
                    return result(frame, ScreenFrameClassification.Classification.OTHER_SCREEN,
                            1.0 - Math.max(validation.templateScore(), validation.histogramScore()),
                            reason);
                }

                String reason = String.format(
                        "8x8 pattern detected but both appearance checks failed (grid=%.2f, template=%.2f [FAIL], hist=%.2f [FAIL])",
                        detection.confidence(),
                        validation.templateScore(),
                        validation.histogramScore());
                log.info("Frame {} -> UNCERTAIN: {}", frame.fileName(), reason);
                return result(frame, ScreenFrameClassification.Classification.UNCERTAIN,
                        Math.min(detection.confidence(), 0.70), reason);
            }

            if (detection.confidence() <= negativeConfidenceThreshold) {
                double partialBoardConfidence = findBestPartialBoard(
                        pixels, grayFrame.cols(), grayFrame.rows());
                if (partialBoardConfidence >= partialBoardConfidenceThreshold) {
                    return result(frame, ScreenFrameClassification.Classification.UNCERTAIN,
                            partialBoardConfidence, "Partial chessboard structure detected");
                }
                return result(frame, ScreenFrameClassification.Classification.OTHER_SCREEN,
                        1.0 - detection.confidence(), "Clear frame with no chessboard structure detected");
            }

            return result(frame, ScreenFrameClassification.Classification.UNCERTAIN,
                    detection.confidence(), "Chessboard structure detection is ambiguous");
        } finally {
            colorFrame.release();
            resizedColorFrame.release();
            grayFrame.release();
        }
    }

    private VisualValidation validateBoardAppearance(
            Mat grayFrame, Mat colorFrame, Detection detection) {
        int x = Math.max(0, Math.min(detection.x(), grayFrame.cols() - 1));
        int y = Math.max(0, Math.min(detection.y(), grayFrame.rows() - 1));
        int w = Math.max(1, Math.min(detection.width(), grayFrame.cols() - x));
        int h = Math.max(1, Math.min(detection.height(), grayFrame.rows() - y));
        Rect region = new Rect(x, y, w, h);

        Mat candidateGray = new Mat(grayFrame, region);
        Mat candidateResizedGray = new Mat();
        Mat matchResult = new Mat();
        Mat candidateColor = new Mat(colorFrame, region);
        Mat candidateHistogram = new Mat();
        try {
            Imgproc.resize(candidateGray, candidateResizedGray,
                    new Size(TEMPLATE_COMPARISON_SIZE, TEMPLATE_COMPARISON_SIZE));
            Imgproc.matchTemplate(
                    candidateResizedGray, referenceGray, matchResult, Imgproc.TM_CCOEFF_NORMED);
            double templateScore = Math.max(0.0, Core.minMaxLoc(matchResult).maxVal);

            computeHsvHistogram(candidateColor, candidateHistogram);
            double histogramScore = Math.max(0.0, Imgproc.compareHist(
                    referenceHistogram, candidateHistogram, Imgproc.HISTCMP_CORREL));

            boolean valid = templateScore >= minimumTemplateMatchScore
                    && histogramScore >= minimumHistogramCorrelation;
            return new VisualValidation(valid, templateScore, histogramScore);
        } finally {
            candidateGray.release();
            candidateResizedGray.release();
            matchResult.release();
            candidateColor.release();
            candidateHistogram.release();
        }
    }

    private void computeHsvHistogram(Mat bgrImage, Mat destinationHistogram) {
        Mat hsv = new Mat();
        Mat mask = new Mat();
        MatOfInt channels = new MatOfInt(0, 1);
        MatOfInt histSize = new MatOfInt(30, 32);
        MatOfFloat ranges = new MatOfFloat(0f, 180f, 0f, 256f);
        try {
            Imgproc.cvtColor(bgrImage, hsv, Imgproc.COLOR_BGR2HSV);
            Imgproc.calcHist(
                    Collections.singletonList(hsv),
                    channels,
                    mask,
                    destinationHistogram,
                    histSize,
                    ranges);
            Core.normalize(destinationHistogram, destinationHistogram, 0.0, 1.0, Core.NORM_MINMAX);
        } finally {
            hsv.release();
            mask.release();
            channels.release();
            histSize.release();
            ranges.release();
        }
    }

    private Detection findBestBoard(byte[] pixels, int imageWidth, int imageHeight) {
        int shorterDimension = Math.min(imageWidth, imageHeight);
        int minimumBoardWidth = Math.max(32, (int) Math.round(shorterDimension * minimumBoardScale));
        int maximumBoardWidth = Math.min(imageWidth,
                (int) Math.round(shorterDimension * maximumBoardScale * boardAspectRatio));
        int widthStep = Math.max(2, (int) Math.round(shorterDimension * boardScaleStep));
        int positionStep = Math.max(2, shorterDimension / 48);

        double bestConfidence = 0.0;
        int bestX = 0;
        int bestY = 0;
        int bestWidth = 1;
        int bestHeight = 1;

        for (int boardWidth = minimumBoardWidth;
             boardWidth <= maximumBoardWidth;
             boardWidth += widthStep) {
            int boardHeight = Math.max(1, (int) Math.round(boardWidth / boardAspectRatio));
            if (boardHeight > imageHeight) {
                continue;
            }
            int maxX = imageWidth - boardWidth;
            int maxY = imageHeight - boardHeight;
            List<Integer> xPositions = candidatePositions(maxX, positionStep);
            List<Integer> yPositions = candidatePositions(maxY, positionStep);
            for (int y : yPositions) {
                for (int x : xPositions) {
                    double score = scoreBoardCandidate(
                            pixels, imageWidth, x, y, boardWidth, boardHeight);
                    if (score > bestConfidence) {
                        bestConfidence = score;
                        bestX = x;
                        bestY = y;
                        bestWidth = boardWidth;
                        bestHeight = boardHeight;
                    }
                }
            }
        }
        return new Detection(bestConfidence, bestX, bestY, bestWidth, bestHeight);
    }

    private List<Integer> candidatePositions(int maximum, int step) {
        List<Integer> positions = new ArrayList<>();
        for (int position = 0; position < maximum; position += step) {
            positions.add(position);
        }
        if (positions.isEmpty() || positions.get(positions.size() - 1) != maximum) {
            positions.add(maximum);
        }
        return positions;
    }

    private double scoreBoardCandidate(
            byte[] pixels, int imageWidth, int x, int y, int boardWidth, int boardHeight) {
        return scoreCheckerGrid(
                pixels, imageWidth, x, y, boardWidth, boardHeight, SQUARES_PER_SIDE);
    }

    private double findBestPartialBoard(byte[] pixels, int imageWidth, int imageHeight) {
        int shorterDimension = Math.min(imageWidth, imageHeight);
        int minimumSquareWidth = Math.max(3, (int) Math.round(shorterDimension * minimumBoardScale / 8.0));
        int maximumSquareWidth = Math.max(minimumSquareWidth,
                (int) Math.round(shorterDimension * maximumBoardScale / 8.0));
        int squareWidthStep = Math.max(1, (int) Math.round(shorterDimension * boardScaleStep / 8.0));
        int positionStep = Math.max(2, shorterDimension / 48);
        double bestConfidence = 0.0;

        for (int squareWidth = minimumSquareWidth;
             squareWidth <= maximumSquareWidth;
             squareWidth += squareWidthStep) {
            int gridSize = SQUARES_PER_SIDE / 2;
            int gridWidth = squareWidth * gridSize;
            int gridHeight = Math.max(1, (int) Math.round(gridWidth / boardAspectRatio));
            if (gridWidth > imageWidth || gridHeight > imageHeight) {
                continue;
            }
            for (int y : candidatePositions(imageHeight - gridHeight, positionStep)) {
                for (int x : candidatePositions(imageWidth - gridWidth, positionStep)) {
                    bestConfidence = Math.max(bestConfidence,
                            scoreCheckerGrid(pixels, imageWidth, x, y, gridWidth, gridHeight, gridSize));
                }
            }
        }
        return bestConfidence;
    }

    private double scoreCheckerGrid(
            byte[] pixels, int imageWidth, int x, int y, int gridWidth, int gridHeight, int squaresPerSide) {
        int squareCount = squaresPerSide * squaresPerSide;
        double[] squareValues = new double[squareCount];
        int index = 0;
        for (int row = 0; row < squaresPerSide; row++) {
            int squareTop = y + row * gridHeight / squaresPerSide;
            int squareBottom = y + (row + 1) * gridHeight / squaresPerSide;
            int squareHeight = squareBottom - squareTop;
            for (int column = 0; column < squaresPerSide; column++) {
                int squareLeft = x + column * gridWidth / squaresPerSide;
                int squareRight = x + (column + 1) * gridWidth / squaresPerSide;
                int squareWidth = squareRight - squareLeft;
                squareValues[index++] = sampleSquareCorners(
                        pixels, imageWidth, squareLeft, squareTop, squareWidth, squareHeight);
            }
        }

        double[] lightParity = new double[squareCount / 2];
        double[] darkParity = new double[squareCount / 2];
        int lightIndex = 0;
        int darkIndex = 0;
        for (int row = 0; row < squaresPerSide; row++) {
            for (int column = 0; column < squaresPerSide; column++) {
                int squareIndex = row * squaresPerSide + column;
                if ((row + column) % 2 == 0) {
                    lightParity[lightIndex++] = squareValues[squareIndex];
                } else {
                    darkParity[darkIndex++] = squareValues[squareIndex];
                }
            }
        }

        double lightMedian = median(lightParity);
        double darkMedian = median(darkParity);
        double parityContrast = Math.abs(lightMedian - darkMedian);
        double[] deviations = new double[squareCount];
        double adjacentContrastTotal = 0.0;
        int adjacentCount = 0;
        int deviationIndex = 0;
        for (int row = 0; row < squaresPerSide; row++) {
            for (int column = 0; column < squaresPerSide; column++) {
                int squareIndex = row * squaresPerSide + column;
                double expected = (row + column) % 2 == 0 ? lightMedian : darkMedian;
                deviations[deviationIndex++] = Math.abs(squareValues[squareIndex] - expected);
                if (column < squaresPerSide - 1) {
                    adjacentContrastTotal += Math.abs(
                            squareValues[squareIndex] - squareValues[squareIndex + 1]);
                    adjacentCount++;
                }
                if (row < squaresPerSide - 1) {
                    adjacentContrastTotal += Math.abs(
                            squareValues[squareIndex] - squareValues[squareIndex + squaresPerSide]);
                    adjacentCount++;
                }
            }
        }

        double medianDeviation = median(deviations);
        double contrastScore = Math.min(1.0, parityContrast / 40.0);
        double patternConsistency = Math.max(0.0,
                1.0 - medianDeviation / Math.max(1.0, parityContrast));
        double averageAdjacentContrast = adjacentContrastTotal / adjacentCount;
        double adjacencyScore = Math.min(1.0, averageAdjacentContrast / 30.0);
        return 0.35 * contrastScore + 0.45 * patternConsistency + 0.20 * adjacencyScore;
    }

    private double sampleSquareCorners(
            byte[] pixels, int imageWidth, int left, int top, int width, int height) {
        int insetX = Math.max(1, width / 4);
        int insetY = Math.max(1, height / 4);
        int right = left + width - 1 - insetX;
        int bottom = top + height - 1 - insetY;
        double[] cornerValues = {
                pixelValue(pixels, imageWidth, left + insetX, top + insetY),
                pixelValue(pixels, imageWidth, right, top + insetY),
                pixelValue(pixels, imageWidth, left + insetX, bottom),
                pixelValue(pixels, imageWidth, right, bottom)
        };
        Arrays.sort(cornerValues);
        return (cornerValues[1] + cornerValues[2]) / 2.0;
    }

    private double pixelValue(byte[] pixels, int imageWidth, int x, int y) {
        return Byte.toUnsignedInt(pixels[y * imageWidth + x]);
    }

    private double calculateImageContrast(byte[] pixels) {
        double mean = 0.0;
        for (byte pixel : pixels) {
            mean += Byte.toUnsignedInt(pixel);
        }
        mean /= pixels.length;

        double variance = 0.0;
        for (byte pixel : pixels) {
            double difference = Byte.toUnsignedInt(pixel) - mean;
            variance += difference * difference;
        }
        return Math.sqrt(variance / pixels.length);
    }

    private double calculateImageSharpness(byte[] pixels, int imageWidth, int imageHeight) {
        double squaredLaplacianTotal = 0.0;
        long sampleCount = 0;
        for (int y = 1; y < imageHeight - 1; y++) {
            for (int x = 1; x < imageWidth - 1; x++) {
                int index = y * imageWidth + x;
                int center = Byte.toUnsignedInt(pixels[index]);
                int laplacian = 4 * center
                        - Byte.toUnsignedInt(pixels[index - 1])
                        - Byte.toUnsignedInt(pixels[index + 1])
                        - Byte.toUnsignedInt(pixels[index - imageWidth])
                        - Byte.toUnsignedInt(pixels[index + imageWidth]);
                squaredLaplacianTotal += (double) laplacian * laplacian;
                sampleCount++;
            }
        }
        return sampleCount == 0 ? 0.0 : Math.sqrt(squaredLaplacianTotal / sampleCount);
    }

    private double median(double[] values) {
        Arrays.sort(values);
        int middle = values.length / 2;
        return values.length % 2 == 0
                ? (values[middle - 1] + values[middle]) / 2.0
                : values[middle];
    }

    private ReferenceData loadBoardReference(ResourceLoader resourceLoader, String boardReferencePath) {
        MatOfByte encodedReference = new MatOfByte();
        Mat referenceColor = null;
        Mat referenceGrayRaw = new Mat();
        Mat normalizedGray = new Mat();
        Mat histogram = new Mat();
        try {
            Resource resource = resourceLoader.getResource(boardReferencePath);
            try (InputStream input = resource.getInputStream()) {
                encodedReference.fromArray(input.readAllBytes());
            }
            referenceColor = Imgcodecs.imdecode(encodedReference, Imgcodecs.IMREAD_COLOR);
            if (referenceColor.empty()) {
                throw new IllegalStateException("OpenCV could not decode board reference: " + boardReferencePath);
            }
            double aspectRatio = (double) referenceColor.cols() / referenceColor.rows();
            Imgproc.cvtColor(referenceColor, referenceGrayRaw, Imgproc.COLOR_BGR2GRAY);
            Imgproc.resize(referenceGrayRaw, normalizedGray,
                    new Size(TEMPLATE_COMPARISON_SIZE, TEMPLATE_COMPARISON_SIZE));
            computeHsvHistogram(referenceColor, histogram);
            log.info("Loaded chessboard reference (geometry + template + HSV histogram) from {}",
                    boardReferencePath);
            return new ReferenceData(aspectRatio, normalizedGray, histogram);
        } catch (IOException exception) {
            normalizedGray.release();
            histogram.release();
            throw new IllegalStateException(
                    "Could not load chessboard reference: " + boardReferencePath, exception);
        } finally {
            encodedReference.release();
            referenceGrayRaw.release();
            if (referenceColor != null) {
                referenceColor.release();
            }
        }
    }

    private ScreenFrameClassification result(
            ScreenFrameImage frame,
            ScreenFrameClassification.Classification classification,
            Double confidence,
            String reason) {
        return new ScreenFrameClassification(
                frame.fileName(),
                frame.timestampSeconds(),
                classification,
                reason,
                confidence,
                ScreenFrameClassification.DetectionSource.OPENCV);
    }

    private void validateConfiguration(
            double positiveThreshold,
            double negativeThreshold,
            double minimumScale,
            double maximumScale,
            double scaleStep,
            double minimumContrast,
            double minimumSharpness,
            double partialThreshold,
            double minTemplateMatch,
            double minHistCorr) {
        if (!Double.isFinite(positiveThreshold) || positiveThreshold <= 0 || positiveThreshold > 1
                || !Double.isFinite(negativeThreshold) || negativeThreshold < 0
                || negativeThreshold >= positiveThreshold) {
            throw new IllegalArgumentException("OpenCV confidence thresholds are invalid");
        }
        if (!Double.isFinite(minimumScale) || minimumScale <= 0
                || !Double.isFinite(maximumScale) || maximumScale < minimumScale
                || maximumScale > 1) {
            throw new IllegalArgumentException("OpenCV board scale range is invalid");
        }
        if (!Double.isFinite(scaleStep) || scaleStep <= 0) {
            throw new IllegalArgumentException("OpenCV board scale step must be greater than zero");
        }
        if (!Double.isFinite(minimumContrast) || minimumContrast < 0) {
            throw new IllegalArgumentException("Minimum frame contrast cannot be negative");
        }
        if (!Double.isFinite(minimumSharpness) || minimumSharpness < 0) {
            throw new IllegalArgumentException("Minimum frame sharpness cannot be negative");
        }
        if (!Double.isFinite(partialThreshold)
                || partialThreshold <= negativeThreshold || partialThreshold > 1) {
            throw new IllegalArgumentException("Partial-board confidence threshold is invalid");
        }
        if (!Double.isFinite(minTemplateMatch) || minTemplateMatch < 0 || minTemplateMatch > 1) {
            throw new IllegalArgumentException("Minimum template match score must be between 0 and 1");
        }
        if (!Double.isFinite(minHistCorr) || minHistCorr < 0 || minHistCorr > 1) {
            throw new IllegalArgumentException("Minimum histogram correlation must be between 0 and 1");
        }
    }

    private record ReferenceData(double aspectRatio, Mat normalizedGray, Mat hsvHistogram) {
    }

    private record Detection(double confidence, int x, int y, int width, int height) {
    }

    private record VisualValidation(boolean isValid, double templateScore, double histogramScore) {
    }
}