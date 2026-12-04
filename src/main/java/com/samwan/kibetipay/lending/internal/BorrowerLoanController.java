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
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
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
    private final LoanRequests requests;

    BorrowerLoanController(LendingQueries queries, RepaymentService repayments, ProductCatalog products,
                           WalletApi wallets, LoanOfferService offers,
                           EligibilityChecks eligibility, LoanRequests requests) {
        this.queries = queries;
        this.repayments = repayments;
        this.products = products;
        this.wallets = wallets;
        this.offers = offers;
        this.eligibility = eligibility;
        this.requests = requests;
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

    /** How much the customer can borrow on each product right now, or why they can't. */
    @GetMapping("/api/loans/limits")
    EligibilityChecks.CustomerEligibility limits() {
        return eligibility.customerLimits(CurrentUser.id());
    }

    /** Agents the customer can ask for a loan. */
    @GetMapping("/api/loans/agents")
    List<LoanRequests.AgentOption> agents() {
        return requests.agentsFor(CurrentUser.id());
    }

    /** Ask an agent for a loan within the customer's limit. Lets that agent see the limit and offer. */
    @PostMapping("/api/loans/requests")
    LoanRequests.CustomerRequest requestLoan(@Valid @RequestBody LoanRequestBody body) {
        return requests.request(CurrentUser.id(), body.agentId(), body.productCode(),
                Money.ofMajor(body.principal(), wallets.defaultCurrency()), Boolean.TRUE.equals(body.rememberAgent()));
    }

    /** The agent filled in first when the customer requests a loan; 204 when none is set. */
    @GetMapping("/api/loans/preferred-agent")
    ResponseEntity<LoanRequests.AgentOption> preferredAgent() {
        return requests.preferredAgent(CurrentUser.id()).map(ResponseEntity::ok)
                .orElse(ResponseEntity.noContent().build());
    }

    @PutMapping("/api/loans/preferred-agent")
    LoanRequests.AgentOption setPreferredAgent(@Valid @RequestBody PreferredAgentBody body) {
        return requests.setPreferredAgent(CurrentUser.id(), body.agentId());
    }

    @DeleteMapping("/api/loans/preferred-agent")
    ResponseEntity<Void> clearPreferredAgent() {
        requests.clearPreferredAgent(CurrentUser.id());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/loans/requests")
    List<LoanRequests.CustomerRequest> myRequests() {
        return requests.forCustomer(CurrentUser.id());
    }

    @PostMapping("/api/loans/requests/{id}/cancel")
    LoanRequests.CustomerRequest cancelRequest(@PathVariable UUID id) {
        return requests.cancel(CurrentUser.id(), id);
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

    record LoanRequestBody(@NotNull UUID agentId, @NotBlank @Size(max = 32) String productCode,
                           @NotNull @DecimalMin("1.00") @Digits(integer = 9, fraction = 2) BigDecimal principal,
                           Boolean rememberAgent) {}

    record PreferredAgentBody(@NotNull UUID agentId) {}

    record RepayRequest(@NotNull @DecimalMin("1.00") @Digits(integer = 9, fraction = 2) BigDecimal amount) {}
}
