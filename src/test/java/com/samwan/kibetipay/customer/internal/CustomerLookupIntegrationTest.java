package com.samwan.kibetipay.customer.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.samwan.kibetipay.TestcontainersConfig;
import com.samwan.kibetipay.customer.internal.CustomerLookup.Match;
import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.wallet.WalletApi;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(properties = {
        "app.ai.enabled=false",
        "app.insights.enabled=false",
        "app.assistant.ingest-on-startup=false",
        "spring.docker.compose.enabled=false"
})
@ActiveProfiles("test")
@Import(TestcontainersConfig.class)
@Testcontainers(disabledWithoutDocker = true)
class CustomerLookupIntegrationTest {

    @MockitoBean EmbeddingModel embeddingModel;

    @Autowired CustomerProfiles profiles;
    @Autowired CustomerLookup lookup;
    @Autowired WalletApi wallets;

    @Test
    void confirmsAPersonByExactPhoneOrUsernameWithAMaskedName() {
        String run = UUID.randomUUID().toString().substring(0, 8);
        String payer = "look-payer-" + run;
        String payee = "look-payee-" + run;
        String noWallet = "look-nowallet-" + run;
        String bare = "look-bare-" + run;
        String phone = randomLocalPhone();
        wallets.open(payer, "KES");
        wallets.open(payee, "KES");
        wallets.open(bare, "KES");
        profiles.save(payee, "Bob  Kamau ", phone);
        profiles.save(noWallet, "Nobody Here", randomLocalPhone());

        for (String typed : new String[] {phone, "+254" + phone.substring(1), phone.substring(1), payee}) {
            var r = lookup.lookup(payer, typed);
            assertThat(r.match()).as(typed).isEqualTo(Match.FOUND);
            assertThat(r.userId()).isEqualTo(payee);
            assertThat(r.displayName()).isEqualTo("Bob K.");
            assertThat(r.phone()).isEqualTo(phone.substring(0, 4) + " ••• " + phone.substring(7));
        }
        assertThat(lookup.lookup(payer, noWallet).match()).isEqualTo(Match.NO_WALLET);
        assertThat(lookup.lookup(payee, phone).match()).isEqualTo(Match.SELF);
        var withoutProfile = lookup.lookup(payer, bare);
        assertThat(withoutProfile.match()).isEqualTo(Match.FOUND);
        assertThat(withoutProfile.displayName()).isNull();

        var unknown = lookup.lookup(payer, "look-nobody-" + run);
        assertThat(unknown.match()).isEqualTo(Match.NOT_FOUND);
        assertThat(unknown.userId()).isNull();
        assertThat(lookup.lookup(payer, randomLocalPhone()).match()).isEqualTo(Match.NOT_FOUND);
        assertThat(lookup.lookup(payer, payee.substring(0, payee.length() - 2)).match())
                .as("no partial matches").isEqualTo(Match.NOT_FOUND);
    }

    @Test
    void phoneNumbersAreUniqueAndValidated() {
        String run = UUID.randomUUID().toString().substring(0, 8);
        String phone = randomLocalPhone();
        profiles.save("look-first-" + run, "First Person", phone);
        assertThatThrownBy(() -> profiles.save("look-second-" + run, "Second Person", "+254" + phone.substring(1)))
                .isInstanceOfSatisfying(DomainException.Conflict.class, e -> assertThat(e.code()).isEqualTo("phone_in_use"));
        assertThatThrownBy(() -> profiles.save("look-third-" + run, "Third", "12"))
                .isInstanceOfSatisfying(DomainException.RuleViolation.class, e -> assertThat(e.code()).isEqualTo("invalid_phone"));
        assertThat(profiles.save("look-first-" + run, "First P. Updated", phone).fullName()).isEqualTo("First P. Updated");
    }

    /** 07xxxxxxxx; random so test runs never collide on the unique phone index. */
    private static String randomLocalPhone() {
        return "07" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
    }
}
