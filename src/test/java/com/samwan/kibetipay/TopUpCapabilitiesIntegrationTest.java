package com.samwan.kibetipay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.is;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.wallet.WalletApi;
import java.util.UUID;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@Tag("financial")
@SpringBootTest(properties = {
        "app.ai.enabled=false", "app.insights.enabled=false", "app.assistant.ingest-on-startup=false",
        "spring.docker.compose.enabled=false", "spring.datasource.password=unused"
})
@ActiveProfiles("prod")
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class TopUpCapabilitiesIntegrationTest {
    private static final String CAPABILITIES = "/api/wallets/me/top-up-capabilities";
    private static final String COLLECTIONS = "/api/mobile-money/collections";
    private static final String RECONCILIATION = "/api/admin/ledger/reconciliation";

    @MockitoBean EmbeddingModel embeddingModel;
    @Autowired MockMvc mvc;
    @Autowired WalletApi wallets;

    private final String owner = "customer-" + UUID.randomUUID();

    @Test
    void productionDefaultsToNoTopUpsButKeepsHistory() throws Exception {
        wallets.open(owner, "KES");
        mvc.perform(get(CAPABILITIES).with(user(owner)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.simulatedDepositEnabled").value(false))
                .andExpect(jsonPath("$.mobileMoneyEnabled").value(false));
        mvc.perform(deposit("12.34").with(user(owner)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("simulated_deposit_disabled"));
        mvc.perform(collection().with(user(owner)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("mobile_money_top_up_disabled"));
        mvc.perform(get(COLLECTIONS).with(user(owner)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
        assertThat(wallets.get(owner, "KES").balance()).isEqualTo(Money.of(0, "KES"));
    }

    @Nested
    @TestPropertySource(properties = "KIBETIPAY_SANDBOX_DEPOSITS=true")
    class Sandbox {
        @Autowired MockMvc sandboxMvc;
        @Autowired WalletApi sandboxWallets;

        @Test
        void optInAllowsOnlyAuthenticatedSimulatedDepositsAndDoesNotGrantAdminAccess() throws Exception {
            sandboxWallets.open(owner, "KES");
            sandboxMvc.perform(get(CAPABILITIES)).andExpect(status().isUnauthorized());
            sandboxMvc.perform(deposit("12.34")).andExpect(status().isUnauthorized());
            sandboxMvc.perform(get(CAPABILITIES).with(user(owner)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.simulatedDepositEnabled").value(true))
                    .andExpect(jsonPath("$.mobileMoneyEnabled").value(false));
            sandboxMvc.perform(collection().with(user(owner))).andExpect(status().isForbidden());
            sandboxMvc.perform(post(RECONCILIATION).with(user(owner))).andExpect(status().isForbidden());
            sandboxMvc.perform(deposit("12.34").with(user(owner)))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.replayed").value(false));
            sandboxMvc.perform(deposit("12.34").with(user(owner)))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.replayed").value(true));
            sandboxMvc.perform(deposit("12.35").with(user(owner))).andExpect(status().isConflict());
            assertThat(sandboxWallets.get(owner, "KES").balance()).isEqualTo(Money.of(1234, "KES"));
            sandboxMvc.perform(post(RECONCILIATION).with(user("operator").roles("ADMIN")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.mismatches.*").value(everyItem(is(0))));
        }
    }

    @Nested
    @ActiveProfiles(value = "test", inheritProfiles = false)
    class LocalSimulator {
        @Autowired MockMvc localMvc;

        @Test
        void bothMethodsWorkWithoutDeploymentOptIn() throws Exception {
            localMvc.perform(post("/api/wallets").with(user(owner))).andExpect(status().isCreated());
            localMvc.perform(get(CAPABILITIES).with(user(owner)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.simulatedDepositEnabled").value(true))
                    .andExpect(jsonPath("$.mobileMoneyEnabled").value(true));
            localMvc.perform(deposit("12.34").with(user(owner))).andExpect(status().isCreated());
            localMvc.perform(collection().with(user(owner))).andExpect(status().isAccepted());
        }
    }

    private static MockHttpServletRequestBuilder deposit(String amount) {
        return post("/api/wallets/me/deposits")
                .header("Idempotency-Key", "sandbox-deposit")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"amount":%s}
                        """.formatted(amount));
    }

    private static MockHttpServletRequestBuilder collection() {
        return post(COLLECTIONS)
                .header("Idempotency-Key", "simulation")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"msisdn":"254700000003","amount":12.34}
                        """);
    }
}
