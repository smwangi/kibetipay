package com.samwan.kibetipay.assistant.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.samwan.kibetipay.TestcontainersConfig;
import com.samwan.kibetipay.shared.error.DomainException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Over real HTTP, because MockMvc never performs the container's dispatch to /error. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.ai.enabled=false",
        "app.insights.enabled=false",
        "app.assistant.ingest-on-startup=false",
        "spring.docker.compose.enabled=false",
        "app.security.users[0].username=err-user",
        "app.security.users[0].password={noop}err-pass"
})
@ActiveProfiles("test")
@Import(TestcontainersConfig.class)
@Testcontainers(disabledWithoutDocker = true)
class ErrorResponsesIntegrationTest {

    @MockitoBean EmbeddingModel embeddingModel;
    @MockitoBean SupportAssistant assistant;

    @Value("${local.server.port}") int port;

    @Test
    void unavailableAssistantIs503WithCode() throws Exception {
        when(assistant.ask(any(), any())).thenThrow(new DomainException.Unavailable(
                "assistant_unavailable", "Try again later.", new RuntimeException("provider-secret")));

        var response = send(ask(), true);

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).contains("assistant_unavailable").doesNotContain("provider-secret");
    }

    @Test
    void unhandledExceptionIs500WithoutInternals() throws Exception {
        when(assistant.ask(any(), any())).thenThrow(new IllegalStateException("internal-detail"));

        var response = send(ask(), true);

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(response.body()).doesNotContain("internal-detail").doesNotContain("IllegalStateException");
    }

    @Test
    void accessRulesAreUnchanged() throws Exception {
        assertThat(send(ask(), false).statusCode()).isEqualTo(401);
        assertThat(send(request("/error").GET(), false).statusCode()).isEqualTo(401);
        assertThat(send(request("/error").GET(), true).statusCode()).isEqualTo(403);
        assertThat(send(request("/actuator/env").GET(), true).statusCode()).isEqualTo(403);
    }

    private HttpRequest.Builder ask() {
        return request("/api/assistant/ask").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"question\":\"What is my balance?\"}"));
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private static HttpResponse<String> send(HttpRequest.Builder request, boolean authenticated) throws Exception {
        if (authenticated) {
            request.header("Authorization", "Basic " + Base64.getEncoder()
                    .encodeToString("err-user:err-pass".getBytes(StandardCharsets.UTF_8)));
        }
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
