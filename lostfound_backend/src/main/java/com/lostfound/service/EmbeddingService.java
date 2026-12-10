package com.lostfound.service;

import com.lostfound.config.EmbeddingProperties;
import com.lostfound.entity.Item;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Slf4j
@Service
public class EmbeddingService {

    public enum TaskType {
        RETRIEVAL_DOCUMENT,
        RETRIEVAL_QUERY
    }

    public enum Provider {
        GEMINI,
        OPENAI,
        NONE
    }

    private final EmbeddingProperties properties;
    private final RestClient geminiClient;
    private final RestClient openAiClient;

    @Autowired
    public EmbeddingService(EmbeddingProperties properties, RestClient.Builder restClientBuilder) {
        this.properties = properties;
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(5));
        requestFactory.setReadTimeout(Duration.ofSeconds(15));

        this.geminiClient = restClientBuilder
                .clone()
                .requestFactory(requestFactory)
                .baseUrl(properties.getGemini().getBaseUrl())
                .build();
        this.openAiClient = restClientBuilder
                .clone()
                .requestFactory(requestFactory)
                .baseUrl(properties.getOpenai().getBaseUrl())
                .build();
    }

    EmbeddingService(EmbeddingProperties properties, RestClient geminiClient, RestClient openAiClient) {
        this.properties = properties;
        this.geminiClient = geminiClient;
        this.openAiClient = openAiClient;
    }

    public boolean isEnabled() {
        return resolveProvider() != Provider.NONE;
    }

    public Provider resolveProvider() {
        String configured = properties.getProvider() == null ? "auto" : properties.getProvider().trim().toLowerCase();
        boolean hasGemini = hasText(properties.getGemini().getApiKey());
        boolean hasOpenAi = hasText(properties.getOpenai().getApiKey());

        return switch (configured) {
            case "gemini" -> hasGemini ? Provider.GEMINI : Provider.NONE;
            case "openai" -> hasOpenAi ? Provider.OPENAI : Provider.NONE;
            default -> {
                if (hasGemini) yield Provider.GEMINI;
                if (hasOpenAi) yield Provider.OPENAI;
                yield Provider.NONE;
            }
        };
    }

    public Optional<float[]> embedDocument(String text) {
        return embed(text, TaskType.RETRIEVAL_DOCUMENT);
    }

    public Optional<float[]> embedQuery(String text) {
        return embed(text, TaskType.RETRIEVAL_QUERY);
    }

    public Optional<String> embedItemAsPgVector(Item item) {
        return embedDocument(buildItemText(item)).map(EmbeddingService::toPgVectorLiteral);
    }

    public Optional<String> embedQueryAsPgVector(String query) {
        return embedQuery(query).map(EmbeddingService::toPgVectorLiteral);
    }

    public Optional<String> embedDocumentAsPgVector(String text) {
        return embedDocument(text).map(EmbeddingService::toPgVectorLiteral);
    }

    public Optional<float[]> embed(String text, TaskType taskType) {
        if (!hasText(text)) {
            return Optional.empty();
        }
        Provider provider = resolveProvider();
        if (provider == Provider.NONE) {
            return Optional.empty();
        }

        try {
            float[] raw = switch (provider) {
                case GEMINI -> callGemini(text.trim(), taskType);
                case OPENAI -> callOpenAi(text.trim());
                case NONE -> null;
            };
            if (raw == null || raw.length == 0) {
                return Optional.empty();
            }
            return Optional.of(normalizeL2(raw));
        } catch (Exception ex) {
            log.warn("Embedding generation failed via {}: {}", provider, ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Canonical text representation of an item for semantic indexing.
     * Deliberately excludes itemType (LOST/FOUND) so a FOUND item ("dark leather billfold")
     * maps closely to a matching LOST item ("black wallet") in vector space.
     */
    public String buildItemText(Item item) {
        StringBuilder sb = new StringBuilder();
        if (hasText(item.getTitle())) {
            sb.append("Title: ").append(item.getTitle().trim());
        }
        if (item.getCategory() != null && hasText(item.getCategory().getName())) {
            sb.append("\nCategory: ").append(item.getCategory().getName().trim());
        }
        if (hasText(item.getDescription())) {
            sb.append("\nDescription: ").append(item.getDescription().trim());
        }
        if (hasText(item.getLocation())) {
            sb.append("\nLocation: ").append(item.getLocation().trim());
        }
        return sb.toString().trim();
    }

    public static String toPgVectorLiteral(float[] vector) {
        StringBuilder sb = new StringBuilder(vector.length * 10 + 2);
        sb.append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(vector[i]);
        }
        sb.append(']');
        return sb.toString();
    }

    static float[] normalizeL2(float[] vector) {
        double sumSq = 0.0;
        for (float v : vector) {
            sumSq += (double) v * v;
        }
        if (sumSq == 0.0) {
            return vector;
        }
        double norm = Math.sqrt(sumSq);
        float[] normalized = new float[vector.length];
        for (int i = 0; i < vector.length; i++) {
            normalized[i] = (float) (vector[i] / norm);
        }
        return normalized;
    }

    private float[] callGemini(String text, TaskType taskType) {
        String model = properties.getGemini().getModel();
        Map<String, Object> body = Map.of(
                "taskType", taskType.name(),
                "outputDimensionality", properties.getDimensions(),
                "content", Map.of("parts", List.of(Map.of("text", text)))
        );

        GeminiEmbedResponse response = geminiClient.post()
                .uri("/v1beta/models/{model}:embedContent", model)
                .header("x-goog-api-key", properties.getGemini().getApiKey())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(GeminiEmbedResponse.class);

        if (response == null || response.embedding() == null || response.embedding().values() == null) {
            return null;
        }
        return toFloatArray(response.embedding().values());
    }

    private float[] callOpenAi(String text) {
        Map<String, Object> body = Map.of(
                "model", properties.getOpenai().getModel(),
                "input", text,
                "dimensions", properties.getDimensions(),
                "encoding_format", "float"
        );

        OpenAiEmbedResponse response = openAiClient.post()
                .uri("/v1/embeddings")
                .header("Authorization", "Bearer " + properties.getOpenai().getApiKey())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(OpenAiEmbedResponse.class);

        if (response == null || response.data() == null || response.data().isEmpty()
                || response.data().get(0).embedding() == null) {
            return null;
        }
        return toFloatArray(response.data().get(0).embedding());
    }

    private static float[] toFloatArray(List<Double> values) {
        float[] result = new float[values.size()];
        for (int i = 0; i < values.size(); i++) {
            Double d = values.get(i);
            result[i] = d != null ? d.floatValue() : 0f;
        }
        return result;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    record GeminiEmbedResponse(GeminiEmbedding embedding) {}
    record GeminiEmbedding(List<Double> values) {}

    record OpenAiEmbedResponse(List<OpenAiEmbeddingData> data) {}
    record OpenAiEmbeddingData(List<Double> embedding) {}
}
