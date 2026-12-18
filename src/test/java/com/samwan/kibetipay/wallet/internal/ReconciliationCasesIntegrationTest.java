package com.samwan.kibetipay.wallet.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.samwan.kibetipay.TestcontainersConfig;
import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.id.Ids;
import com.samwan.kibetipay.support.Race;
import com.samwan.kibetipay.wallet.internal.ReconciliationCases.Case;
import com.samwan.kibetipay.wallet.internal.ReconciliationCases.Event;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

@Tag("financial")
@SpringBootTest(properties = {
        "app.ai.enabled=false", "app.insights.enabled=false", "app.assistant.ingest-on-startup=false",
        "spring.docker.compose.enabled=false", "app.reconciliation.interval=PT1H"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
@DirtiesContext
class ReconciliationCasesIntegrationTest {
    private static final String RUN = "/api/admin/ledger/reconciliation";
    private static final String CASES = RUN + "/cases";

    @MockitoBean EmbeddingModel embeddingModel;
    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired MeterRegistry metrics;
    @Autowired LedgerReconciliation reconciliation;
    @Autowired ReconciliationCases cases;

    @Test
    @Transactional
    void ownerMustProveThisCheckCleanEvenAfterACleanScheduledRun() throws Exception {
        UUID first = emptyJournal();
        mvc.perform(post(RUN).with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mismatches.unbalanced_journal").value(1))
                .andExpect(jsonPath("$.samples[0].subject").value(first.toString()));
        UUID id = onlyOpen().id();
        mvc.perform(action(id, "claim", "admin", "Investigating missing legs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.owner").value("admin"))
                .andExpect(jsonPath("$.claimedAt").isNotEmpty());

        addLegs(first, "KES");
        reconciliation.scheduled();
        mvc.perform(get(CASES).with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(id.toString()))
                .andExpect(jsonPath("$.items[0].owner").value("admin"))
                .andExpect(jsonPath("$.items[0].mismatches").value(0));

        UUID next = emptyJournal();
        mvc.perform(action(id, "close", "admin", "Previously clean"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("check_still_failing"));
        assertThat(onlyOpen().mismatches()).isOne();
        assertThat(entries(next)).isZero();

        // The journal now balances, but a different check fails. It gets its own case.
        addLegs(next, "USD");
        mvc.perform(action(id, "close", "admin", "Verified both legs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.closedAt").isNotEmpty())
                .andExpect(jsonPath("$.mismatches").value(0));
        assertThat(onlyOpen().checkName()).isEqualTo("entry_currency");
        assertThat(entries(next)).isEqualTo(2);
        mvc.perform(get(CASES + "/{id}/history", id).with(user("reviewer").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].action").value("CLOSED"))
                .andExpect(jsonPath("$[0].actor").value("admin"))
                .andExpect(jsonPath("$[0].reason").value("Verified both legs"))
                .andExpect(jsonPath("$[0].mismatches").value(0))
                .andExpect(jsonPath("$[2].action").value("CLOSE_REFUSED"))
                .andExpect(jsonPath("$[2].mismatches").value(1))
                .andExpect(jsonPath("$[5].action").value("CLAIMED"))
                .andExpect(jsonPath("$[5].reason").value("Investigating missing legs"))
                .andExpect(jsonPath("$[6].action").value("OPENED"));

        emptyJournal();
        reconciliation.run();
        assertThat(cases.list(false, null, 10).items()).filteredOn(c -> c.checkName().equals("unbalanced_journal"))
                .singleElement().satisfies(c -> {
                    assertThat(c.id()).isNotEqualTo(id);
                    assertThat(c.owner()).isNull();
                });
        mvc.perform(get(CASES).param("closed", "true").with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.id == '" + id + "')].closedAt").isNotEmpty());
    }

    @Test
    @Transactional
    void adminBoundaryAndOwnershipCannotBeBypassedWithClientFields() throws Exception {
        emptyJournal();
        reconciliation.scheduled();
        UUID id = onlyOpen().id();
        mvc.perform(get(CASES)).andExpect(status().isUnauthorized());
        mvc.perform(post(RUN).with(user("user"))).andExpect(status().isForbidden());
        mvc.perform(get(CASES).with(user("user"))).andExpect(status().isForbidden());
        mvc.perform(get(CASES + "/{id}", id).with(user("user"))).andExpect(status().isForbidden());
        mvc.perform(get(CASES + "/{id}/history", id).with(user("user"))).andExpect(status().isForbidden());
        for (String operation : new String[] {"claim", "close"}) {
            mvc.perform(action(id, operation, "admin", "investigate").with(user("user")))
                    .andExpect(status().isForbidden());
            mvc.perform(action(id, operation, "admin", "   ")).andExpect(status().isBadRequest());
            mvc.perform(action(id, operation, "admin", "note\\u0000text")).andExpect(status().isBadRequest());
            mvc.perform(action(id, operation, "admin", "x".repeat(501))).andExpect(status().isBadRequest());
            mvc.perform(action(id, operation, "admin", "investigate")
                            .content("{\"reason\":\"investigate\",\"owner\":\"other\",\"mismatches\":0}"))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(action(id, "close", "admin", "unclaimed")).andExpect(status().isConflict());
        mvc.perform(action(id, "claim", "admin", "investigate")).andExpect(status().isOk());
        mvc.perform(action(id, "close", "other", "not mine")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("case_not_owner"));
        mvc.perform(get(CASES + "/{id}", id).with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.owner").value("admin"));
        mvc.perform(get(CASES + "/{id}", UUID.randomUUID()).with(user("admin").roles("ADMIN")))
                .andExpect(status().isNotFound());
        assertThat(cases.history(id, Long.MAX_VALUE, 10)).extracting(Event::action)
                .containsExactly("CLAIMED", "OPENED");
    }

    @Test
    void competingScansClaimsAndClosuresProduceOneDurableOutcome() throws Exception {
        UUID journal = emptyJournal();
        var scans = Race.run(4, 4, i -> reconciliation::run);
        assertThat(Race.failures(scans)).isEmpty();
        UUID id = onlyOpen().id();
        var claims = Race.run(4, 4, i -> () -> cases.claim(id, "admin-" + i, "investigating"));
        Case claimed = winner(claims, "case_claimed");
        mvc.perform(action(id, "close", claimed.owner(), "still broken")).andExpect(status().isConflict());
        assertThat(cases.history(id, Long.MAX_VALUE, 10)).extracting(Event::action).contains("CLOSE_REFUSED");
        assertThat(entries(journal)).isZero();

        addLegs(journal, "KES");
        var cleanRuns = metrics.counter("kibetipay.reconciliation.runs", "scope", "ledger", "result", "clean");
        var lastRun = metrics.get("kibetipay.reconciliation.last.run").tag("scope", "ledger").gauge();
        var mismatches = metrics.get("kibetipay.reconciliation.mismatches")
                .tags("scope", "ledger", "check", "unbalanced_journal").gauge();
        double previousRuns = cleanRuns.count();
        double previousRunTime = lastRun.value();
        // Bypass HTTP validation to force a failed event insert after the clean recheck.
        assertThatThrownBy(() -> reconciliation.close(id, claimed.owner(), ""))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(cases.get(id).closedAt()).isNull();
        assertThat(cases.get(id).mismatches()).isOne();
        assertThat(cleanRuns.count()).isEqualTo(previousRuns);
        assertThat(lastRun.value()).isEqualTo(previousRunTime);
        assertThat(mismatches.value()).isOne();

        var closures = Race.run(4, 4, i -> () -> reconciliation.close(id, claimed.owner(), "verified-" + i));
        Case closed = winner(closures, "case_closed");
        assertThat(cleanRuns.count()).isEqualTo(previousRuns + 1);
        assertThat(mismatches.value()).isZero();
        assertThat(closed.closedAt()).isEqualTo(closed.lastCheckedAt()).isNotNull();
        assertThat(cases.get(id)).isEqualTo(closed);
        assertThat(cases.list(false, null, 10).items()).isEmpty();
        assertThat(cases.history(id, Long.MAX_VALUE, 100)).extracting(Event::action)
                .containsOnlyOnce("OPENED", "CLAIMED", "CLOSE_REFUSED", "CLOSED");
        assertThat(entries(journal)).isEqualTo(2);
        assertThat(reconciliation.run().clean()).isTrue();
    }

    private Case winner(List<Object> outcomes, String conflict) {
        assertThat(Race.failures(outcomes)).hasSize(3).allSatisfy(ex ->
                assertThat(ex).isInstanceOfSatisfying(DomainException.Conflict.class,
                        failure -> assertThat(failure.code()).isEqualTo(conflict)));
        return Race.successes(outcomes, Case.class).getFirst();
    }

    private Case onlyOpen() {
        var active = cases.list(false, null, 10).items();
        assertThat(active).hasSize(1);
        return active.getFirst();
    }

    private MockHttpServletRequestBuilder action(UUID id, String operation, String actor, String reason) {
        return post(CASES + "/{id}/{operation}", id, operation).with(user(actor).roles("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"" + reason + "\"}");
    }

    private UUID emptyJournal() {
        UUID journal = Ids.newId();
        jdbc.sql("INSERT INTO wallet_journal (id, reference, kind, created_at) VALUES (:id, :ref, 'TEST', now())")
                .param("id", journal).param("ref", "case-test:" + journal).update();
        return journal;
    }

    private void addLegs(UUID journal, String currency) {
        jdbc.sql("""
                INSERT INTO wallet_ledger_entry
                    (id, journal_id, wallet_id, direction, amount_minor, currency, balance_after, created_at)
                SELECT gen_random_uuid(), :journal, id, leg.direction, 100, :currency, leg.balance_after, now()
                FROM wallet_account CROSS JOIN (VALUES ('DEBIT', -100), ('CREDIT', 0)) AS leg(direction, balance_after)
                WHERE owner_id = 'system:float' AND currency = 'KES'
                """).param("journal", journal).param("currency", currency).update();
    }

    private long entries(UUID journal) {
        return jdbc.sql("SELECT count(*) FROM wallet_ledger_entry WHERE journal_id = :id")
                .param("id", journal).query(Long.class).single();
    }
}
