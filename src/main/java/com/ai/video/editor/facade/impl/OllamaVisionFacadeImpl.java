package com.ai.video.editor.facade.impl;

import com.ai.video.editor.dto.ScreenFrameClassification;
import com.ai.video.editor.dto.ScreenFrameImage;
import com.ai.video.editor.facade.OllamaVisionFacade;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

@Service
@Slf4j
public class OllamaVisionFacadeImpl implements OllamaVisionFacade {
    private static final String CLASSIFICATION_PROMPT = """
            Classify every image in the supplied order. Return only a JSON object with a "results" array.
            Each result must contain its zero-based "index", a "classification", and a brief "reason".
            Allowed classifications:
            - CHESS_GAME: A Chess.com live gameplay interface is visible. Look for the chessboard together with game-related interface elements.
            - OTHER_SCREEN: Another tab, YouTube, viewers page, desktop, or unrelated content is visible.
            - UNCERTAIN: The image is unclear, incomplete, or doesn't provide enough evidence.
            Do not infer a chess game from a chessboard alone; require visible game-related interface evidence.
            Use UNCERTAIN when evidence is insufficient.
            """;

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final String model;

    public OllamaVisionFacadeImpl(
            ObjectMapper objectMapper,
            @Value("${video.ollama.base-url:http://localhost:11434}") String baseUrl,
            @Value("${video.ollama.model:gemma4:12b}") String model) {
        this.objectMapper = objectMapper;
        this.restClient = RestClient.builder().baseUrl(baseUrl).build();
        this.model = model;
    }

    @Override
    public List<ScreenFrameClassification> classifyFrames(List<ScreenFrameImage> frames) throws IOException {
        if (frames == null || frames.isEmpty()) {
            return List.of();
        }

        try {
            return requestClassifications(frames);
        } catch (IOException | RuntimeException exception) {
            log.warn("Ollama returned an invalid batch for frames {}; retrying individually",
                    frames.stream().map(ScreenFrameImage::fileName).toList(), exception);
        }

        List<ScreenFrameClassification> classifications = new ArrayList<>(frames.size());
        for (ScreenFrameImage frame : frames) {
            try {
                classifications.add(requestClassifications(List.of(frame)).getFirst());
            } catch (IOException | RuntimeException exception) {
                log.warn("Ollama classification failed for frame {}", frame.fileName(), exception);
                classifications.add(uncertainClassification(frame));
            }
        }
        return List.copyOf(classifications);
    }

    private List<ScreenFrameClassification> requestClassifications(List<ScreenFrameImage> frames)
            throws IOException {
        List<String> images = frames.stream()
                .map(frame -> Base64.getEncoder().encodeToString(frame.imageBytes()))
                .toList();
        Map<String, Object> request = Map.of(
                "model", model,
                "stream", false,
                "format", "json",
                "messages", List.of(Map.of(
                        "role", "user",
                        "content", CLASSIFICATION_PROMPT,
                        "images", images)));

        JsonNode response;
        try {
            response = restClient.post()
                    .uri("/api/chat")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(request)
                    .retrieve()
                    .body(JsonNode.class);
        } catch (RestClientException exception) {
            throw new IOException("Ollama vision request failed", exception);
        }
        String content = response == null ? null : response.path("message").path("content").asText(null);
        if (content == null || content.isBlank()) {
            throw new IOException("Ollama returned an empty vision response");
        }
        return parseClassifications(content, frames);
    }

    private ScreenFrameClassification uncertainClassification(ScreenFrameImage frame) {
        return new ScreenFrameClassification(
                frame.fileName(),
                frame.timestampSeconds(),
                ScreenFrameClassification.Classification.UNCERTAIN,
                "Ollama could not produce a valid classification",
                null,
                ScreenFrameClassification.DetectionSource.OLLAMA);
    }

    private List<ScreenFrameClassification> parseClassifications(
            String content, List<ScreenFrameImage> frames) throws IOException {
        JsonNode root;
        try {
            root = objectMapper.readTree(content);
        } catch (RuntimeException exception) {
            throw new IOException("Ollama returned invalid classification JSON", exception);
        }
        JsonNode results = root == null ? null : root.path("results");
        if (results == null || !results.isArray() || results.size() != frames.size()) {
            throw new IOException("Ollama returned an incomplete classification result");
        }

        ScreenFrameClassification[] orderedResults = new ScreenFrameClassification[frames.size()];
        for (JsonNode item : results) {
            int index = item.path("index").asInt(-1);
            String label = item.path("classification").asText(null);
            String reason = item.path("reason").asText("");
            if (index < 0 || index >= frames.size() || orderedResults[index] != null) {
                throw new IOException("Ollama returned an invalid classification index");
            }

            ScreenFrameClassification.Classification classification;
            try {
                classification = ScreenFrameClassification.Classification.valueOf(label);
            } catch (IllegalArgumentException | NullPointerException exception) {
                throw new IOException("Ollama returned an unsupported screen classification", exception);
            }
            ScreenFrameImage frame = frames.get(index);
            orderedResults[index] = new ScreenFrameClassification(
                    frame.fileName(),
                    frame.timestampSeconds(),
                    classification,
                    reason,
                    null,
                    ScreenFrameClassification.DetectionSource.OLLAMA);
        }

        List<ScreenFrameClassification> parsedResults = new ArrayList<>(orderedResults.length);
        for (ScreenFrameClassification result : orderedResults) {
            if (result == null) {
                throw new IOException("Ollama omitted a screen classification");
            }
            parsedResults.add(result);
        }
        return List.copyOf(parsedResults);
    }
}
