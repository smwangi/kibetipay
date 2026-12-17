package com.samwan.kibetipay.transfer.internal.web;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.samwan.kibetipay.shared.security.CurrentUser;
import com.samwan.kibetipay.transfer.internal.command.ReversalHandler;
import com.samwan.kibetipay.transfer.internal.command.ReversalHandler.Decision;
import com.samwan.kibetipay.transfer.internal.command.ReversalHandler.Receipt;
import com.samwan.kibetipay.transfer.internal.query.ReversalQueries;
import com.samwan.kibetipay.transfer.internal.query.ReversalQueries.Review;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/transfers")
class ReversalController {
    private static final String KEY = "[A-Za-z0-9-]{8,64}";
    private final ReversalHandler commands;
    private final ReversalQueries queries;

    ReversalController(ReversalHandler commands, ReversalQueries queries) {
        this.commands = commands;
        this.queries = queries;
    }

    // In particular, never silently treat an attempted partial refund as a full reversal.
    interface StrictBody {
        @JsonAnySetter
        default void rejectUnknown(String field, Object value) {
            throw new IllegalArgumentException("Unexpected reversal field: " + field);
        }
    }

    record Request(@NotBlank @Size(max = 500) String reason) implements StrictBody {}

    record ReviewDecision(@NotBlank @Pattern(regexp = "APPROVE|REJECT") String decision,
                          @NotBlank @Size(max = 500) String reason) implements StrictBody {}

    @PostMapping("/{transferId}/reversals")
    Receipt request(@PathVariable UUID transferId, @RequestHeader("Idempotency-Key") @Pattern(regexp = KEY) String key,
                    @Valid @RequestBody Request body) {
        return commands.request(transferId, CurrentUser.id(), key, body.reason());
    }

    @PostMapping("/reversals/{id}/decision")
    Receipt decide(@PathVariable UUID id, @RequestHeader("Idempotency-Key") @Pattern(regexp = KEY) String key,
                   @Valid @RequestBody ReviewDecision body) {
        return commands.decide(id, CurrentUser.id(), key, Decision.valueOf(body.decision()), body.reason());
    }

    @GetMapping("/reversals/{id}")
    Review get(@PathVariable UUID id) {
        return queries.get(id);
    }

    @GetMapping("/reversals")
    List<Review> pending() {
        return queries.pending();
    }
}
