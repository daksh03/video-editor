package com.ai.video.editor.service;

import com.ai.video.editor.dto.ScreenFrameClassification;
import com.ai.video.editor.dto.ScreenFrameImage;
import lombok.extern.slf4j.Slf4j;
import org.opencv.core.Core;
import org.opencv.core.Mat;
import org.opencv.core.MatOfByte;
import org.opencv.core.Rect;
import org.opencv.core.Size;
import org.opencv.imgcodecs.Imgcodecs;
import org.opencv.imgproc.Imgproc;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Service;

import java.io.IOException;

@Service
@Slf4j
public class OpenCvScreenClassifier {
    private static final double SCALE_EPSILON = 1e-9;
    private static final double MAX_ALLOWED_SCALE = 1.0;

    private final boolean enabled;
    private final Mat boardTemplate;
    private final double confidenceThreshold;
    private final double minimumTemplateScale;
    private final double maximumTemplateScale;
    private final double templateScaleStep;

    public OpenCvScreenClassifier(
            ResourceLoader resourceLoader,
            @Value("${video.screen-detection.opencv.enabled:true}") boolean enabled,
            @Value("${video.screen-detection.opencv.template-path:classpath:templates/template.jpg}")
                    String templatePath,
            @Value("${video.screen-detection.opencv.confidence-threshold:0.85}")
                    double confidenceThreshold,
            @Value("${video.screen-detection.opencv.minimum-template-scale:0.10}")
                    double minimumTemplateScale,
            @Value("${video.screen-detection.opencv.maximum-template-scale:0.65}")
                    double maximumTemplateScale,
            @Value("${video.screen-detection.opencv.template-scale-step:0.05}")
                    double templateScaleStep) {
        validateConfiguration(
                confidenceThreshold, minimumTemplateScale, maximumTemplateScale, templateScaleStep);
        this.enabled = enabled;
        this.confidenceThreshold = confidenceThreshold;
        this.minimumTemplateScale = minimumTemplateScale;
        this.maximumTemplateScale = maximumTemplateScale;
        this.templateScaleStep = templateScaleStep;
        this.boardTemplate = enabled ? loadBoardPattern(resourceLoader, templatePath) : new Mat();
        log.info("OpenCV screen classifier enabled: {}, confidence threshold: {}",
                enabled, confidenceThreshold);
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

        Mat grayFrame = new Mat();
        try {
            Imgproc.cvtColor(colorFrame, grayFrame, Imgproc.COLOR_BGR2GRAY);
            double confidence = findBestMatch(grayFrame);
            if (confidence >= confidenceThreshold) {
                log.debug("OpenCV detected chessboard in {} with confidence {}",
                        frame.fileName(), confidence);
                return result(frame, ScreenFrameClassification.Classification.CHESS_GAME,
                        confidence, "Chessboard template matched");
            }
            return result(frame, ScreenFrameClassification.Classification.UNCERTAIN,
                    confidence, "Chessboard template match was below threshold");
        } finally {
            colorFrame.release();
            grayFrame.release();
        }
    }

    private double findBestMatch(Mat grayFrame) {
        double bestConfidence = -1.0;
        int scaleCount = (int) Math.floor(
                (maximumTemplateScale - minimumTemplateScale) / templateScaleStep + SCALE_EPSILON);
        for (int scaleIndex = 0; scaleIndex <= scaleCount; scaleIndex++) {
            double scale = minimumTemplateScale + scaleIndex * templateScaleStep;
            int width = (int) Math.round(boardTemplate.cols() * scale);
            int height = (int) Math.round(boardTemplate.rows() * scale);
            if (width < 8 || height < 8 || width > grayFrame.cols() || height > grayFrame.rows()) {
                continue;
            }

            Mat resizedTemplate = new Mat();
            Mat matchResult = new Mat();
            try {
                Imgproc.resize(boardTemplate, resizedTemplate, new Size(width, height));
                Imgproc.matchTemplate(grayFrame, resizedTemplate, matchResult, Imgproc.TM_CCOEFF_NORMED);
                double confidence = Core.minMaxLoc(matchResult).maxVal;
                if (Double.isFinite(confidence)) {
                    bestConfidence = Math.max(bestConfidence, confidence);
                }
            } finally {
                resizedTemplate.release();
                matchResult.release();
            }
        }
        return bestConfidence;
    }

    private Mat loadBoardPattern(ResourceLoader resourceLoader, String templatePath) {
        MatOfByte encodedTemplate = new MatOfByte();
        Mat template = null;
        Mat grayTemplate = new Mat();
        Mat boardPattern = null;
        try {
            Resource resource = resourceLoader.getResource(templatePath);
            try (var input = resource.getInputStream()) {
                encodedTemplate.fromArray(input.readAllBytes());
            }
            template = Imgcodecs.imdecode(encodedTemplate, Imgcodecs.IMREAD_COLOR);
            if (template.empty()) {
                throw new IllegalStateException("OpenCV could not decode board template: " + templatePath);
            }
            Imgproc.cvtColor(template, grayTemplate, Imgproc.COLOR_BGR2GRAY);

            int x = grayTemplate.cols() / 4;
            int y = grayTemplate.rows() / 4;
            int width = grayTemplate.cols() / 2;
            int height = grayTemplate.rows() / 2;
            boardPattern = grayTemplate.submat(new Rect(x, y, width, height));
            Mat centerBoardPattern = boardPattern.clone();
            log.info("Loaded OpenCV board template from {}", templatePath);
            return centerBoardPattern;
        } catch (IOException exception) {
            throw new IllegalStateException("Could not load OpenCV board template: " + templatePath, exception);
        } finally {
            encodedTemplate.release();
            if (template != null) {
                template.release();
            }
            grayTemplate.release();
            if (boardPattern != null) {
                boardPattern.release();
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
            double threshold, double minimumScale, double maximumScale, double scaleStep) {
        if (!Double.isFinite(threshold) || threshold < -1.0 || threshold > 1.0) {
            throw new IllegalArgumentException("OpenCV confidence threshold must be between -1 and 1");
        }
        if (!Double.isFinite(minimumScale) || minimumScale <= 0
                || !Double.isFinite(maximumScale) || maximumScale < minimumScale
                || maximumScale > MAX_ALLOWED_SCALE) {
            throw new IllegalArgumentException("OpenCV template scale range is invalid");
        }
        if (!Double.isFinite(scaleStep) || scaleStep <= 0) {
            throw new IllegalArgumentException("OpenCV template scale step must be greater than zero");
        }
    }
}
