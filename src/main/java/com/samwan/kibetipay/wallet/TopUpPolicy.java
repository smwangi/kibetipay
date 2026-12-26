package com.samwan.kibetipay.wallet;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Customer-initiated top-ups only; existing collection settlement and recovery remain available. */
@Component
public class TopUpPolicy {
    public record Capabilities(boolean simulatedDepositEnabled, boolean mobileMoneyEnabled) {}

    private final Capabilities capabilities;

    public TopUpPolicy(Environment environment, @Value("${app.sandbox.deposits}") boolean sandboxDeposits) {
        boolean localSimulator = environment.matchesProfiles("(dev | test) & !prod");
        this.capabilities = new Capabilities(localSimulator || sandboxDeposits, localSimulator);
    }

    public Capabilities capabilities() {
        return capabilities;
    }
}
