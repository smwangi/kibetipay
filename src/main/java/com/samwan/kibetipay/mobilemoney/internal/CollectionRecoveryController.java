package com.samwan.kibetipay.mobilemoney.internal;

import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class CollectionRecoveryController {
    private final CollectionRecovery recovery;
    private final CollectionService collections;

    CollectionRecoveryController(CollectionRecovery recovery, CollectionService collections) {
        this.recovery = recovery;
        this.collections = collections;
    }

    @GetMapping("/api/admin/mobile-money/collections/unresolved")
    List<CollectionRecovery.Unresolved> unresolved(@RequestParam(required = false) UUID after) {
        return recovery.unresolved(after);
    }

    @PostMapping("/api/admin/mobile-money/collections/{id}/check")
    CollectionService.Result check(@PathVariable UUID id) {
        return collections.check(id);
    }
}
