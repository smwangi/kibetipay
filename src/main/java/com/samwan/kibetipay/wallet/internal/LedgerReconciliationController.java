package com.samwan.kibetipay.wallet.internal;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.samwan.kibetipay.shared.paging.Cursor;
import com.samwan.kibetipay.shared.paging.Page;
import com.samwan.kibetipay.shared.security.CurrentUser;
import com.samwan.kibetipay.wallet.internal.ReconciliationCases.Case;
import com.samwan.kibetipay.wallet.internal.ReconciliationCases.Event;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/ledger/reconciliation")
class LedgerReconciliationController {

    private final LedgerReconciliation reconciliation;
    private final ReconciliationCases cases;

    LedgerReconciliationController(LedgerReconciliation reconciliation, ReconciliationCases cases) {
        this.reconciliation = reconciliation;
        this.cases = cases;
    }

    @PostMapping
    LedgerReconciliation.Report run() {
        return reconciliation.run();
    }

    @GetMapping("/cases")
    Page<Case> list(@RequestParam(defaultValue = "false") boolean closed,
                    @RequestParam(required = false) String cursor,
                    @RequestParam(defaultValue = "50") int limit) {
        return cases.list(closed, Cursor.decode(cursor), Page.clampLimit(limit));
    }

    @GetMapping("/cases/{id}")
    Case get(@PathVariable UUID id) {
        return cases.get(id);
    }

    @GetMapping("/cases/{id}/history")
    List<Event> history(@PathVariable UUID id, @RequestParam(required = false) Long before,
                        @RequestParam(defaultValue = "50") int limit) {
        return cases.history(id, before == null ? Long.MAX_VALUE : before, Page.clampLimit(limit));
    }

    record Action(@NotBlank @Size(max = 500) @Pattern(regexp = "[^\\x00]*") String reason) {
        @JsonAnySetter
        void rejectUnknown(String field, Object value) {
            throw new IllegalArgumentException("Unexpected reconciliation field: " + field);
        }
    }

    @PostMapping("/cases/{id}/claim")
    Case claim(@PathVariable UUID id, @Valid @RequestBody Action body) {
        return cases.claim(id, CurrentUser.id(), body.reason().strip());
    }

    @PostMapping("/cases/{id}/close")
    Case close(@PathVariable UUID id, @Valid @RequestBody Action body) {
        return reconciliation.close(id, CurrentUser.id(), body.reason().strip());
    }
}
