package com.samwan.kibetipay.transfer.internal.web;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.samwan.kibetipay.shared.paging.Cursor;
import com.samwan.kibetipay.shared.paging.Page;
import com.samwan.kibetipay.shared.security.CurrentUser;
import com.samwan.kibetipay.transfer.internal.DisputeStatus;
import com.samwan.kibetipay.transfer.internal.command.DisputeHandler;
import com.samwan.kibetipay.transfer.internal.command.DisputeHandler.Receipt;
import com.samwan.kibetipay.transfer.internal.query.DisputeQueries;
import com.samwan.kibetipay.transfer.internal.query.DisputeQueries.Audit;
import com.samwan.kibetipay.transfer.internal.query.DisputeQueries.QueueItem;
import com.samwan.kibetipay.transfer.internal.query.DisputeQueries.Summary;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class DisputeController {
    private static final String PARTY = "/api/transfers/{transferId}/dispute";
    private static final String ADMIN = "/api/admin/transfers/disputes";
    private static final String KEY = "[A-Za-z0-9-]{8,64}";

    private final DisputeHandler commands;
    private final DisputeQueries queries;

    DisputeController(DisputeHandler commands, DisputeQueries queries) {
        this.commands = commands;
        this.queries = queries;
    }

    record Reason(@NotBlank @Size(max = 500) @Pattern(regexp = "[^\\x00]+") String reason) {
        @JsonAnySetter
        void rejectUnknown(String field, Object value) {
            throw new IllegalArgumentException("Unexpected dispute field");
        }

        @Override
        public String toString() {
            return "Reason[redacted]";
        }
    }

    @PostMapping(PARTY)
    Receipt open(@PathVariable UUID transferId, @RequestHeader("Idempotency-Key") @Pattern(regexp = KEY) String key,
                 @Valid @RequestBody Reason body) {
        return commands.open(transferId, CurrentUser.id(), key, body.reason());
    }

    @GetMapping(PARTY)
    Summary status(@PathVariable UUID transferId) {
        return queries.forParty(transferId, CurrentUser.id());
    }

    @GetMapping(ADMIN)
    Page<QueueItem> queue(@RequestParam(defaultValue = "OPEN") DisputeStatus status,
                          @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "20") int limit) {
        return queries.queue(status, Cursor.decode(cursor), limit);
    }

    @GetMapping(ADMIN + "/{id}")
    Audit audit(@PathVariable UUID id) {
        return queries.audit(id);
    }

    @PostMapping(ADMIN + "/{id}/claim")
    Receipt claim(@PathVariable UUID id, @RequestHeader("Idempotency-Key") @Pattern(regexp = KEY) String key,
                  @Valid @RequestBody Reason body) {
        return commands.claim(id, CurrentUser.id(), key, body.reason());
    }

    @PostMapping(ADMIN + "/{id}/resolve")
    Receipt resolve(@PathVariable UUID id, @RequestHeader("Idempotency-Key") @Pattern(regexp = KEY) String key,
                    @Valid @RequestBody Reason body) {
        return commands.resolve(id, CurrentUser.id(), key, body.reason());
    }
}
