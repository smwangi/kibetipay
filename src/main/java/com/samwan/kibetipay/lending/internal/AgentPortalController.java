package com.samwan.kibetipay.lending.internal;

import com.samwan.kibetipay.lending.internal.AgentPortalQueries.AgentPerformance;
import com.samwan.kibetipay.lending.internal.AgentPortalQueries.BookFilter;
import com.samwan.kibetipay.lending.internal.AgentPortalQueries.BookLoan;
import com.samwan.kibetipay.lending.internal.AgentPortalQueries.Overview;
import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.shared.paging.Page;
import com.samwan.kibetipay.shared.security.CurrentUser;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The agent portal's read endpoints. Each is scoped to the calling agent's own network (itself
 * and every sub-agent below it); a caller who isn't an agent gets {@code not_an_agent}.
 */
@RestController
class AgentPortalController {

    private final AgentPortalQueries queries;

    AgentPortalController(AgentPortalQueries queries) {
        this.queries = queries;
    }

    /** Network totals, money collected and the caller's commission for the last {@code days} days. */
    @GetMapping("/api/agents/me/overview")
    Overview overview(@RequestParam(defaultValue = "30") int days) {
        return queries.overview(CurrentUser.id(), days);
    }

    /** One row per agent in the caller's network (caller first): book health and period activity. */
    @GetMapping("/api/agents/me/network/performance")
    List<AgentPerformance> performance(@RequestParam(defaultValue = "30") int days) {
        return queries.network(CurrentUser.id(), AgentPortalQueries.clampDays(days));
    }

    /**
     * The network's loan book, newest application first. {@code filter} is one of ALL, OFFERED,
     * PENDING, ACTIVE, OVERDUE, DEFAULTED, REPAID, DECLINED; {@code agentId} narrows to one agent.
     */
    @GetMapping("/api/agents/me/loans")
    Page<BookLoan> book(@RequestParam(defaultValue = "ALL") String filter,
                        @RequestParam(required = false) UUID agentId,
                        @RequestParam(required = false) String cursor,
                        @RequestParam(defaultValue = "25") int limit) {
        BookFilter parsed;
        try {
            parsed = BookFilter.valueOf(filter.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new DomainException.RuleViolation("invalid_filter", "Unknown loan filter " + filter);
        }
        return queries.book(CurrentUser.id(), parsed, agentId, cursor, limit);
    }
}
