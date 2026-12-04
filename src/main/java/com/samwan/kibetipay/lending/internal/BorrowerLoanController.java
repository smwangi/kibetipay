package com.samwan.kibetipay.lending.internal;

import com.samwan.kibetipay.lending.LendingQueries;
import com.samwan.kibetipay.lending.LendingQueries.CustomerLoanDetail;
import com.samwan.kibetipay.lending.LendingQueries.CustomerLoanSummary;
import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.money.Money;
import com.samwan.kibetipay.shared.security.CurrentUser;
import com.samwan.kibetipay.wallet.WalletApi;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Borrower-facing endpoints. They return the customer views: no credit score, and a fixed
 * plain-language decline message instead of the raw decision reasons (credit codes, fraud rules,
 * analyst notes), which stay on the admin side.
 */
@RestController
class BorrowerLoanController {

    private final LendingQueries queries;
    private final RepaymentService repayments;
    private final ProductCatalog products;
    private final WalletApi wallets;
    private final LoanOfferService offers;
    private final EligibilityChecks eligibility;

    BorrowerLoanController(LendingQueries queries, RepaymentService repayments, ProductCatalog products,
                           WalletApi wallets, LoanOfferService offers,
                           EligibilityChecks eligibility) {
        this.queries = queries;
        this.repayments = repayments;
        this.products = products;
        this.wallets = wallets;
        this.offers = offers;
        this.eligibility = eligibility;
    }

    @GetMapping("/api/loans/products")
    List<Product> products() {
        return products.active();
    }

    @GetMapping("/api/loans")
    List<CustomerLoanSummary> mine() {
        return queries.loansOf(CurrentUser.id()).stream().map(CustomerLoanSummary::of).toList();
    }

    @GetMapping("/api/loans/{id}")
    CustomerLoanDetail get(@PathVariable UUID id) {
        return queries.loan(id, CurrentUser.id())
                .map(d -> CustomerLoanDetail.of(d, wallets.defaultCurrency()))
                .orElseThrow(() -> new DomainException.NotFound("loan_not_found", "No loan " + id));
    }

    @GetMapping("/api/loans/{id}/offer")
    LoanOfferService.Offer offer(@PathVariable UUID id) {
        return offers.offer(id, CurrentUser.id());
    }

    @PostMapping("/api/loans/{id}/offer/accept")
    LoanOfferService.Response accept(@PathVariable UUID id) {
        return offers.respond(id, CurrentUser.id(), true);
    }

    @PostMapping("/api/loans/{id}/offer/decline")
    LoanOfferService.Response decline(@PathVariable UUID id) {
        return offers.respond(id, CurrentUser.id(), false);
    }

    /** Agents asking to see this customer's borrowing limit, and agents who currently can. */
    @GetMapping("/api/loans/eligibility-checks")
    List<EligibilityChecks.CustomerRequest> eligibilityChecks() {
        return eligibility.forCustomer(CurrentUser.id());
    }

    @PostMapping("/api/loans/eligibility-checks/{id}/allow")
    EligibilityChecks.CustomerRequest allowEligibilityCheck(@PathVariable UUID id) {
        return eligibility.allow(CurrentUser.id(), id);
    }

    /** Denies an open request, or withdraws permission already given. */
    @PostMapping("/api/loans/eligibility-checks/{id}/deny")
    EligibilityChecks.CustomerRequest denyEligibilityCheck(@PathVariable UUID id) {
        return eligibility.deny(CurrentUser.id(), id);
    }

    /** Repay from the wallet (top it up via M-Pesa deposit first). */
    @PostMapping("/api/loans/{id}/repayments")
    RepaymentService.Receipt repay(@PathVariable UUID id, @RequestHeader("Idempotency-Key") String key,
                                   @Valid @RequestBody RepayRequest body) {
        String me = CurrentUser.id();
        return repayments.repay(id, me, RepaymentService.Channel.WALLET,
                Money.ofMajor(body.amount(), wallets.defaultCurrency()), "wallet:" + me + ":" + key);
    }

    record RepayRequest(@NotNull @DecimalMin("1.00") @Digits(integer = 9, fraction = 2) BigDecimal amount) {}
}
