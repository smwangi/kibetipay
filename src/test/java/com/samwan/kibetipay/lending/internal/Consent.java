package com.samwan.kibetipay.lending.internal;

/** Test shortcut: the agent asks and the customer allows, as they must before any offer. */
final class Consent {

    private Consent() {
    }

    static void grant(EligibilityChecks checks, String agentUserId, String borrowerId) {
        var check = checks.request(agentUserId, borrowerId);
        checks.allow(borrowerId, check.id());
    }
}
