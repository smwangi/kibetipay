package com.samwan.kibetipay.customer.internal;

import com.samwan.kibetipay.customer.CustomerDirectory.Profile;
import com.samwan.kibetipay.wallet.WalletApi;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * "Who is this?" before paying someone or offering them a loan. Matches only an exact phone number
 * or username, never a partial one, so it confirms a person the caller already knows instead of
 * listing customers. It shows a masked name ("Bob K."), as M-Pesa does before you confirm.
 */
@Service
class CustomerLookup {

    enum Match { FOUND, NO_WALLET, NOT_FOUND, SELF }

    /**
     * {@code userId} is what the follow-up request (transfer, eligibility check) sends; it is null
     * when nothing matched. {@code displayName} is null for an account without a profile.
     */
    record Result(Match match, String userId, String displayName, String phone) {}

    private final CustomerProfiles profiles;
    private final WalletApi wallets;
    private final LookupRateLimiter limiter;

    CustomerLookup(CustomerProfiles profiles, WalletApi wallets, LookupRateLimiter limiter) {
        this.profiles = profiles;
        this.wallets = wallets;
        this.limiter = limiter;
    }

    Result lookup(String callerId, String query) {
        limiter.acquire(callerId);
        String q = query.trim();
        Optional<String> phone = PhoneNumbers.normalize(q);
        Optional<Profile> profile = phone.isPresent() ? profiles.byPhone(phone.get()) : profiles.profile(q);
        String userId = profile.map(Profile::userId).orElse(phone.isPresent() ? null : q);
        if (userId == null) {
            return new Result(Match.NOT_FOUND, null, null, null);
        }
        boolean hasWallet = wallets.exists(userId, wallets.defaultCurrency());
        if (profile.isEmpty() && !hasWallet) {
            return new Result(Match.NOT_FOUND, null, null, null);
        }
        String name = profile.map(p -> PhoneNumbers.maskName(p.fullName())).orElse(null);
        String masked = profile.map(p -> PhoneNumbers.mask(p.phone())).orElse(null);
        Match match = userId.equals(callerId) ? Match.SELF : hasWallet ? Match.FOUND : Match.NO_WALLET;
        return new Result(match, userId, name, masked);
    }
}
