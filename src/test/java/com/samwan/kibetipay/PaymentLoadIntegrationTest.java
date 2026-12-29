package com.samwan.kibetipay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.support.Race;
import com.samwan.kibetipay.wallet.WalletApi;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Tag("financial")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
        "spring.docker.compose.enabled=false",
        "app.ai.enabled=false",
        "app.insights.enabled=false",
        "app.assistant.ingest-on-startup=false",
        "app.search.enabled=false",
        "app.ledger.default-currency=KES",
        "logging.level.kibetipay.transfer.events=WARN"
})
@ActiveProfiles("test")
@Import(TestcontainersConfig.class)
@DirtiesContext
class PaymentLoadIntegrationTest {

    private static final int SENDERS = 25;
    private static final int PAYMENTS = 4;
    private static final int WORKERS = 4;
    private static final int EXPECTED = SENDERS * PAYMENTS;
    private static final String RECIPIENT = "load-recipient";
    private static final String ADMIN = "load-admin";
    private static final Money FUNDING = Money.of(100_00, "KES");
    private static final Money PAYMENT = Money.of(10_00, "KES");
    private static final Money OVERDRAW = Money.of(101_00, "KES");

    @MockitoBean EmbeddingModel embeddingModel;
    @Autowired WalletApi wallets;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper mapper;
    @Value("${local.server.port}") int port;

    @DynamicPropertySource
    static void users(DynamicPropertyRegistry properties) {
        for (int i = 0; i <= SENDERS; i++) {
            String prefix = "app.security.users[" + i + "].";
            String name = i == SENDERS ? ADMIN : "load-sender-" + i;
            properties.add(prefix + "username", () -> name);
            properties.add(prefix + "password", () -> "{noop}synthetic");
        }
        properties.add("app.security.users[" + SENDERS + "].roles[0]", () -> "ADMIN");
    }

    record Attempt(String key, Money amount, HttpRequest request) {}
    record Sample(Attempt attempt, int status, JsonNode body, long nanos) {}

    @Test
    @Timeout(120)
    void concurrentPaymentsSettleExactlyOnce() throws Exception {
        var attempts = prepareWorkload();
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(Duration.ofSeconds(3)).build()) {
            long start = System.nanoTime();
            var outcomes = Race.run(attempts.size(), WORKERS, i -> () -> send(client, attempts.get(i)));
            long elapsed = System.nanoTime() - start;
            var samples = Race.successes(outcomes, Sample.class);
            report(samples, elapsed, attempts.size());
            assertThat(Race.failures(outcomes)).isEmpty();

            var receipts = verifyResponses(samples);
            awaitSettlement(receipts, start);
            verifyLedger(client, receipts);
            assertThat(Duration.ofNanos(elapsed)).isLessThanOrEqualTo(Duration.ofSeconds(60));
        }
    }

    private List<Attempt> prepareWorkload() {
        wallets.open(RECIPIENT, "KES");
        var attempts = new ArrayList<Attempt>();
        var retries = new ArrayList<Attempt>();
        for (int i = 0; i < SENDERS; i++) {
            String sender = "load-sender-" + i;
            wallets.open(sender, "KES");
            wallets.deposit(sender, FUNDING, "deposit:" + sender);
            for (int j = 0; j < PAYMENTS; j++) {
                attempts.add(transfer(sender, sender + "-" + j, PAYMENT));
            }
            retries.add(attempts.getLast());
            attempts.add(transfer(sender, sender + "-overdraw", OVERDRAW));
        }
        attempts.addAll(retries);
        return attempts;
    }

    private Attempt transfer(String sender, String key, Money amount) {
        String body = mapper.writeValueAsString(Map.of("recipient", RECIPIENT, "amount", amount.toMajor()));
        return new Attempt(key, amount, request(sender, "/api/transfers")
                .header("Idempotency-Key", key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build());
    }

    private HttpRequest.Builder request(String user, String path) {
        String auth = Base64.getEncoder().encodeToString((user + ":synthetic").getBytes(StandardCharsets.UTF_8));
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10)).header("Authorization", "Basic " + auth);
    }

    private Sample send(HttpClient client, Attempt attempt) throws Exception {
        long start = System.nanoTime();
        var response = client.send(attempt.request(), HttpResponse.BodyHandlers.ofString());
        long nanos = System.nanoTime() - start;
        return new Sample(attempt, response.statusCode(), mapper.readTree(response.body()), nanos);
    }

    private void report(List<Sample> samples, long elapsed, int attempts) {
        long accepted = samples.stream().filter(s -> s.attempt().amount().equals(PAYMENT) && s.status() == 202).count();
        long refused = samples.stream().filter(s -> s.attempt().amount().equals(OVERDRAW) && s.status() == 422
                && "insufficient_funds".equals(s.body().path("code").asString())).count();
        long[] times = samples.stream().mapToLong(Sample::nanos).sorted().toArray();
        assertThat(times).as("no HTTP samples from %d requests", attempts).isNotEmpty();
        long p95 = times[(int) Math.ceil(times.length * 0.95) - 1];
        long p99 = times[(int) Math.ceil(times.length * 0.99) - 1];
        System.out.printf(Locale.ROOT, "Payment load: POSTs=%d/%d, %.2f responses/s, p95=%.2f ms, p99=%.2f ms, "
                        + "accepted=%d/%d, insufficient_funds=%d/%d, unexpected=%d%n",
                samples.size(), attempts, samples.size() * 1e9 / elapsed, p95 / 1e6, p99 / 1e6,
                accepted, EXPECTED + SENDERS, refused, SENDERS, attempts - accepted - refused);
        assertThat(Duration.ofNanos(p95)).isLessThanOrEqualTo(Duration.ofSeconds(5));
        assertThat(Duration.ofNanos(p99)).isLessThanOrEqualTo(Duration.ofSeconds(8));
    }

    private Map<String, UUID> verifyResponses(List<Sample> samples) {
        var originals = new HashMap<String, UUID>();
        var retries = new HashMap<String, UUID>();
        for (Sample sample : samples) {
            String key = sample.attempt().key();
            if (sample.attempt().amount().equals(OVERDRAW)) {
                assertThat(sample.status()).as(key).isEqualTo(422);
                assertThat(sample.body().required("code").asString()).isEqualTo("insufficient_funds");
            } else {
                assertThat(sample.status()).as(key).isEqualTo(202);
                var responses = sample.body().required("replayed").asBoolean() ? retries : originals;
                UUID id = UUID.fromString(sample.body().required("transferId").asString());
                assertThat(responses.put(key, id)).as("duplicate response for %s", key).isNull();
            }
        }
        assertThat(originals).hasSize(EXPECTED).containsAllEntriesOf(retries);
        assertThat(originals.values()).doesNotHaveDuplicates();
        assertThat(retries).hasSize(SENDERS);
        return originals;
    }

    private void awaitSettlement(Map<String, UUID> receipts, long start) {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(jdbc.sql("SELECT count(*) FROM transfer WHERE status = 'PENDING_RISK'")
                        .query(Long.class).single()).as("pending transfers").isZero());
        var completed = jdbc.sql("SELECT idempotency_key, id FROM transfer WHERE status = 'COMPLETED'")
                .query((rs, row) -> Map.entry(rs.getString(1), rs.getObject(2, UUID.class))).list();
        System.out.printf(Locale.ROOT, "Payment load: completed=%d/%d, observed settlement=%.2f payments/s%n",
                completed.size(), EXPECTED, completed.size() * 1e9 / (System.nanoTime() - start));
        assertThat(completed).containsExactlyInAnyOrderElementsOf(receipts.entrySet());
        assertThat(jdbc.sql("SELECT count(*) FROM transfer").query(Long.class).single()).isEqualTo(EXPECTED);
    }

    private void verifyLedger(HttpClient client, Map<String, UUID> receipts) throws Exception {
        assertThat(jdbc.sql("SELECT reference FROM wallet_journal WHERE kind = 'TRANSFER'").query(String.class).list())
                .containsExactlyInAnyOrderElementsOf(receipts.values().stream().map(id -> "transfer:" + id).toList());
        for (int i = 0; i < SENDERS; i++) {
            assertThat(wallets.get("load-sender-" + i, "KES").balance())
                    .isEqualTo(Money.of(FUNDING.minor() - PAYMENTS * PAYMENT.minor(), "KES"));
        }
        assertThat(wallets.get(RECIPIENT, "KES").balance()).isEqualTo(Money.of(EXPECTED * PAYMENT.minor(), "KES"));

        var check = request(ADMIN, "/api/admin/ledger/reconciliation")
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        var response = client.send(check, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        var report = mapper.readTree(response.body());
        assertThat(report.required("samples")).isEqualTo(mapper.createArrayNode());
        var mismatches = report.required("mismatches");
        for (String checkName : List.of("unbalanced_journal", "balance_drift", "entry_currency", "trial_balance")) {
            assertThat(mismatches.required(checkName).asLong()).as(checkName).isZero();
        }
    }
}
