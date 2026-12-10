package com.lostfound.service;

import com.lostfound.config.EmbeddingProperties;
import com.lostfound.entity.Category;
import com.lostfound.entity.Item;
import com.lostfound.entity.enums.ItemType;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class EmbeddingServiceTest {

    @Test
    void returnsEmptyWhenNoApiKeyConfigured() {
        EmbeddingProperties props = new EmbeddingProperties();
        EmbeddingService service = new EmbeddingService(props, RestClient.builder());

        assertThat(service.isEnabled()).isFalse();
        assertThat(service.resolveProvider()).isEqualTo(EmbeddingService.Provider.NONE);
        assertThat(service.embedQuery("black leather wallet")).isEmpty();
    }

    @Test
    void callsGeminiApiAndNormalizesEmbedding() {
        EmbeddingProperties props = new EmbeddingProperties();
        props.setProvider("gemini");
        props.setDimensions(3);
        props.getGemini().setApiKey("test-gemini-key");
        props.getGemini().setModel("gemini-embedding-001");

        RestClient.Builder builder = RestClient.builder().baseUrl(props.getGemini().getBaseUrl());
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RestClient geminiClient = builder.build();

        server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-embedding-001:embedContent"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-goog-api-key", "test-gemini-key"))
                .andExpect(jsonPath("$.taskType").value("RETRIEVAL_QUERY"))
                .andExpect(jsonPath("$.outputDimensionality").value(3))
                .andExpect(jsonPath("$.content.parts[0].text").value("dark leather billfold"))
                .andRespond(withSuccess("""
                        {"embedding":{"values":[3.0, 4.0, 0.0]}}
                        """, MediaType.APPLICATION_JSON));

        EmbeddingService service = new EmbeddingService(props, geminiClient, RestClient.create());
        Optional<float[]> result = service.embedQuery("dark leather billfold");

        server.verify();
        assertThat(result).isPresent();
        assertThat(result.get()[0]).isCloseTo(0.6f, within(1e-5f));
        assertThat(result.get()[1]).isCloseTo(0.8f, within(1e-5f));
        assertThat(result.get()[2]).isCloseTo(0.0f, within(1e-5f));
    }

    @Test
    void callsOpenAiApiWhenProviderIsOpenAi() {
        EmbeddingProperties props = new EmbeddingProperties();
        props.setProvider("auto");
        props.setDimensions(2);
        props.getOpenai().setApiKey("test-openai-key");
        props.getOpenai().setModel("text-embedding-3-small");

        RestClient.Builder builder = RestClient.builder().baseUrl(props.getOpenai().getBaseUrl());
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RestClient openAiClient = builder.build();

        server.expect(requestTo("https://api.openai.com/v1/embeddings"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer test-openai-key"))
                .andExpect(jsonPath("$.model").value("text-embedding-3-small"))
                .andExpect(jsonPath("$.dimensions").value(2))
                .andExpect(jsonPath("$.input").value("silver keys"))
                .andRespond(withSuccess("""
                        {"data":[{"embedding":[0.0, 5.0]}]}
                        """, MediaType.APPLICATION_JSON));

        EmbeddingService service = new EmbeddingService(props, RestClient.create(), openAiClient);
        Optional<String> literal = service.embedDocumentAsPgVector("silver keys");

        server.verify();
        assertThat(literal).contains("[0.0,1.0]");
    }

    @Test
    void returnsEmptyGracefullyWhenExternalApiFails() {
        EmbeddingProperties props = new EmbeddingProperties();
        props.setProvider("gemini");
        props.getGemini().setApiKey("test-gemini-key");

        RestClient.Builder builder = RestClient.builder().baseUrl(props.getGemini().getBaseUrl());
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RestClient geminiClient = builder.build();

        server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-embedding-001:embedContent"))
                .andRespond(withServerError());

        EmbeddingService service = new EmbeddingService(props, geminiClient, RestClient.create());
        assertThat(service.embedQuery("umbrella")).isEmpty();
    }

    @Test
    void buildItemTextIncludesRelevantFieldsAndExcludesItemType() {
        EmbeddingService service = new EmbeddingService(new EmbeddingProperties(), RestClient.builder());
        Item item = Item.builder()
                .title("Black wallet")
                .description("Leather bifold with silver zip")
                .category(Category.builder().id(6).name("Other").build())
                .location("Main Library")
                .itemType(ItemType.LOST)
                .build();

        String text = service.buildItemText(item);
        assertThat(text).contains("Title: Black wallet");
        assertThat(text).contains("Category: Other");
        assertThat(text).contains("Description: Leather bifold with silver zip");
        assertThat(text).contains("Location: Main Library");
        assertThat(text).doesNotContain("LOST");
    }
}
