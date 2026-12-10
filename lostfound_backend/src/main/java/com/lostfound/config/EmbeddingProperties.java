package com.lostfound.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "app.embedding")
public class EmbeddingProperties {

    private String provider = "auto";
    private int dimensions = 768;
    private double similarityThreshold = 0.45;
    private double matchThreshold = 0.60;
    private boolean backfillOnStartup = true;
    private BackfillProperties backfill = new BackfillProperties();
    private GeminiProperties gemini = new GeminiProperties();
    private OpenAiProperties openai = new OpenAiProperties();

    @Getter
    @Setter
    public static class BackfillProperties {
        private int batchSize = 20;
        private int maxPerRun = 200;
        private long delayMs = 250L;
    }

    @Getter
    @Setter
    public static class GeminiProperties {
        private String apiKey = "";
        private String model = "gemini-embedding-001";
        private String baseUrl = "https://generativelanguage.googleapis.com";
    }

    @Getter
    @Setter
    public static class OpenAiProperties {
        private String apiKey = "";
        private String model = "text-embedding-3-small";
        private String baseUrl = "https://api.openai.com";
    }
}
