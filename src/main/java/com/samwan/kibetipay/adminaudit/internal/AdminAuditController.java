package com.samwan.kibetipay.adminaudit.internal;

import com.samwan.kibetipay.shared.paging.Page;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AdminAuditController {
    private final AdminAuditLog log;

    AdminAuditController(AdminAuditLog log) {
        this.log = log;
    }

    @GetMapping("/api/admin/audit")
    Page<AdminAuditLog.Entry> history(@RequestParam(required = false) @Nullable String cursor,
                                      @RequestParam(defaultValue = "50") int limit) {
        return log.history(cursor, limit);
    }
}
