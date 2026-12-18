package com.samwan.kibetipay.adminaudit.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doThrow;

import com.samwan.kibetipay.TestcontainersConfig;
import com.samwan.kibetipay.adminaudit.internal.AdminAuditLog.Entry;
import com.samwan.kibetipay.shared.paging.Page;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.ai.enabled=false", "app.insights.enabled=false",
        "app.assistant.ingest-on-startup=false", "spring.docker.compose.enabled=false",
        "app.security.users[0].username=operator", "app.security.users[0].password={noop}test-password",
        "app.security.users[0].roles[0]=ADMIN",
        "app.security.users[1].username=member", "app.security.users[1].password={noop}test-password"
})
@ActiveProfiles("test")
@Import({TestcontainersConfig.class, AdminAuditIntegrationTest.FailingController.class})
class AdminAuditIntegrationTest {
    private static final String AUDIT = "/api/admin/audit";
    private static final String ADMIN = "operator";

    @MockitoBean EmbeddingModel embeddingModel;
    @MockitoSpyBean AdminAuditLog audit;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper mapper;
    @Value("${local.server.port}") int port;

    @Test
    void successfulUpdateRecordsOnlyTheTemplateAndAuthenticatedActor() throws Exception {
        int before = count();
        var response = send(ADMIN, "PUT", "/api/admin/customers/private-user?note=query-secret",
                """
                {"fullName":"Private Example","phone":"0712345678"}
                """);
        assertThat(response.statusCode()).isEqualTo(200);
        awaitCount(before + 1);

        Entry entry = history("?limit=1").items().getFirst();
        assertThat(entry.actor()).isEqualTo(ADMIN);
        assertThat(entry.action()).isEqualTo("PUT /api/admin/customers/{userId}");
        assertThat(entry.targetId()).isNull();
        assertThat(entry.recordedAt()).isNotNull();
        assertThat(entry.httpStatus()).isEqualTo(200);
        assertThat(jdbc.sql("SELECT row_to_json(a)::text FROM admin_request_audit a WHERE id = :id")
                .param("id", entry.id()).query(String.class).single())
                .doesNotContain("private-user", "query-secret", "Private Example", "712345678",
                        "key-secret", "test-password", "Basic ", "spoofed");
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void auditFailurePreservesSuccessfulResponseAndCommittedProfile(CapturedOutput output) throws Exception {
        int before = count();
        doThrow(new IllegalStateException("audit-store-secret"))
                .when(audit).append(ADMIN, "PUT /api/admin/customers/{userId}", null, 200);

        var response = send(ADMIN, "PUT", "/api/admin/customers/member?note=query-secret",
                """
                {"fullName":"Saved Example","phone":"0798765432"}
                """);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(mapper.readTree(response.body()).get("fullName").asString()).isEqualTo("Saved Example");
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(output.getAll())
                .contains("Failed to persist admin request audit (IllegalStateException)"));
        assertThat(output.getAll()).doesNotContain("audit-store-secret", "query-secret", "key-secret",
                "Saved Example", "798765432", "test-password");
        assertThat(count()).isEqualTo(before);

        var profile = send("member", "GET", "/api/customers/me", "");
        assertThat(profile.statusCode()).isEqualTo(200);
        assertThat(mapper.readTree(profile.body())).isEqualTo(mapper.readTree(response.body()));
    }

    @Test
    void abbreviatedPaddedUuidRecordsTheTargetAcceptedByMvc() throws Exception {
        int before = count();
        String path = "/api/admin/transfers/%20abcdef01-2-4000-8000-123456789ab%20/reversals";
        assertThat(send(ADMIN, "POST", path, "{\"reason\":\"example\"}").statusCode()).isEqualTo(404);
        awaitCount(before + 1);
        assertThat(history("?limit=1").items().getFirst().targetId())
                .isEqualTo(UUID.fromString("abcdef01-0002-4000-8000-0123456789ab"));
    }

    @Test
    void repeatedImportsHaveSeparateOutcomesWithoutCopyingBodyOrResponseIds() throws Exception {
        int before = count();
        String path = "/api/admin/mobile-money/expected-payments";
        String body = """
                {"provider":"simulator","reference":"private-reference","direction":"COLLECTION",
                 "amountMinor":100,"currency":"KES"}
                """;
        assertThat(send(ADMIN, "POST", path, body).statusCode()).isEqualTo(200);
        assertThat(send(ADMIN, "POST", path, body).statusCode()).isEqualTo(409);
        awaitCount(before + 2);
        var entries = history("?limit=2").items();
        assertThat(entries).extracting(Entry::httpStatus).containsExactlyInAnyOrder(200, 409);
        assertThat(entries).allSatisfy(entry -> {
            assertThat(entry.action()).isEqualTo("POST " + path);
            assertThat(entry.targetId()).isNull();
        });
    }

    @Test
    void domainRollbackValidationAndSecurityDenialEachRecordOneAttempt() throws Exception {
        int before = count();
        UUID id = UUID.randomUUID();
        String path = "/api/admin/transfers/" + id + "/reversals";
        String reason = "{\"reason\":\"body-secret\"}";
        assertThat(send(ADMIN, "POST", path, reason).statusCode()).isEqualTo(404);
        assertThat(send(ADMIN, "POST", path, "{}").statusCode()).isEqualTo(400);
        assertThat(send("member", "POST", path, reason).statusCode()).isEqualTo(403);
        awaitCount(before + 3);

        var entries = history("?limit=3").items();
        assertThat(entries).extracting(Entry::httpStatus).containsExactlyInAnyOrder(404, 400, 403);
        assertThat(entries).allSatisfy(entry -> {
            assertThat(entry.actor()).isEqualTo(entry.httpStatus() == 403 ? "member" : ADMIN);
            assertThat(entry.action()).isEqualTo("POST /api/admin/transfers/{transferId}/reversals");
            assertThat(entry.targetId()).isEqualTo(id);
        });
    }

    @Test
    void unhandledErrorIsNotRecordedAsSuccessOrDuplicatedByErrorDispatch() throws Exception {
        int before = count();
        UUID id = UUID.randomUUID();
        assertThat(send(ADMIN, "DELETE", "/api/admin/examples/" + id, "").statusCode()).isEqualTo(500);
        awaitCount(before + 1);
        Entry entry = history("?limit=1").items().getFirst();
        assertThat(entry.httpStatus()).isEqualTo(500);
        assertThat(entry.targetId()).isEqualTo(id);
        assertThat(entry.action()).isEqualTo("DELETE /api/admin/examples/{id}");
    }

    @Test
    void unknownPathsAndInvalidTargetsNeverBecomeAuditData() throws Exception {
        int before = count();
        assertThat(send(ADMIN, "POST", "/api/admin/transfers/path-secret/approve", "").statusCode()).isEqualTo(400);
        assertThat(send(ADMIN, "PATCH", "/api/admin/unknown/key-secret?token=secret", "").statusCode())
                .isBetween(400, 499);
        awaitCount(before + 2);
        var entries = history("?limit=2").items();
        assertThat(entries).extracting(Entry::action)
                .containsExactlyInAnyOrder("POST /api/admin/transfers/{id}/approve", "PATCH /api/admin/**");
        assertThat(entries).allMatch(entry -> entry.targetId() == null);
    }

    @Test
    void onlyAdminsCanReadBoundedPagesAndReadsAndUnauthenticatedCallsAreExcluded() throws Exception {
        jdbc.sql("""
                INSERT INTO admin_request_audit (actor, action, http_status)
                SELECT 'fixture', 'POST /api/admin/agents', 201 FROM generate_series(1, 101)
                """).update();
        int before = count();
        assertThat(send(null, "GET", AUDIT, "").statusCode()).isEqualTo(401);
        assertThat(send("member", "GET", AUDIT, "").statusCode()).isEqualTo(403);
        assertThat(send(null, "POST", "/api/admin/agents", "{}").statusCode()).isEqualTo(401);
        assertThat(send(ADMIN, "POST", "/api/assistant/ask", "{}").statusCode()).isEqualTo(400);
        assertThat(send(ADMIN, "GET", AUDIT + "?cursor=bad", "").statusCode()).isEqualTo(422);

        var first = history("?limit=5000");
        assertThat(first.items()).hasSize(100);
        assertThat(first.nextCursor()).isNotBlank();
        var second = history("?limit=0&cursor=" + first.nextCursor());
        assertThat(second.items()).hasSize(1).doesNotContainAnyElementsOf(first.items());
        assertThat(count()).isEqualTo(before);
    }

    @Test
    void databaseRejectsRewritingOrRemovingHistory() {
        jdbc.sql("""
                INSERT INTO admin_request_audit (actor, action, http_status)
                VALUES ('fixture', 'POST /api/admin/agents', 201)
                """).update();
        int before = count();
        for (String sql : new String[]{"UPDATE admin_request_audit SET actor = 'changed'",
                "DELETE FROM admin_request_audit", "TRUNCATE admin_request_audit"}) {
            assertThatThrownBy(() -> jdbc.sql(sql).update()).isInstanceOf(DataAccessException.class)
                    .hasStackTraceContaining("append-only");
        }
        assertThat(count()).isEqualTo(before);
    }

    private int count() {
        return jdbc.sql("SELECT count(*) FROM admin_request_audit").query(Integer.class).single();
    }

    private void awaitCount(int expected) {
        // The server can flush the response before the security filter unwinds.
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(count()).isEqualTo(expected));
    }

    private Page<Entry> history(String query) throws Exception {
        var response = send(ADMIN, "GET", AUDIT + query, "");
        assertThat(response.statusCode()).isEqualTo(200);
        return mapper.readValue(response.body(), new TypeReference<>() {});
    }

    private HttpResponse<String> send(@Nullable String user, String method, String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "key-secret")
                .header("X-Actor", "spoofed")
                .method(method, HttpRequest.BodyPublishers.ofString(body));
        if (user != null) {
            String basic = Base64.getEncoder()
                    .encodeToString((user + ":test-password").getBytes(StandardCharsets.UTF_8));
            request.header("Authorization", "Basic " + basic);
        }
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @TestComponent
    @RestController
    static class FailingController {
        @DeleteMapping("/api/admin/examples/{id}")
        void fail(@PathVariable UUID id) {
            throw new IllegalStateException("simulated failure");
        }
    }
}
