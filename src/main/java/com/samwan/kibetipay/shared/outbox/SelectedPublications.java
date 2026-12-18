package com.samwan.kibetipay.shared.outbox;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.modulith.events.ResubmissionOptions;
import org.springframework.modulith.events.core.EventPublicationRegistry;
import org.springframework.modulith.events.core.EventPublicationRepository.FailedCriteria;
import org.springframework.modulith.events.core.EventSerializer;
import org.springframework.modulith.events.core.PublicationTargetIdentifier;
import org.springframework.modulith.events.core.TargetEventPublication;
import org.springframework.modulith.events.support.PersistentApplicationEventMulticaster;
import org.springframework.stereotype.Component;

@Aspect
@Component
class SelectedPublications {

    private static final Logger log = LoggerFactory.getLogger(SelectedPublications.class);
    private final ScopedValue<List<UUID>> selection = ScopedValue.newInstance();
    private final JdbcClient jdbc;
    private final EventSerializer serializer;
    private final EventPublicationRegistry registry;
    private final PersistentApplicationEventMulticaster multicaster;

    SelectedPublications(JdbcClient jdbc, EventSerializer serializer, EventPublicationRegistry registry,
                         PersistentApplicationEventMulticaster multicaster) {
        this.jdbc = jdbc;
        this.serializer = serializer;
        this.registry = registry;
        this.multicaster = multicaster;
    }

    boolean resubmit(List<UUID> ids) {
        var claimed = new AtomicBoolean();
        var options = ResubmissionOptions.defaults().withBatchSize(ids.size())
                .withFilter(publication -> publication instanceof Selected && ids.contains(publication.getIdentifier()));
        ScopedValue.where(selection, ids).run(() -> registry.processFailedPublications(options, publication -> {
            claimed.set(true);
            if (publication.getEvent() instanceof Unreadable) {
                log.warn("Cannot read outbox publication {}", publication.getIdentifier());
                fail(publication);
            } else {
                multicaster.getTransactionalEventListeners().invoke(publication, this::fail);
            }
        }));
        return claimed.get();
    }

    private void fail(TargetEventPublication publication) {
        registry.markFailed(publication.getEvent(), publication.getTargetIdentifier());
    }

    // Modulith 2.2's FailedCriteria has no ID selector. Narrow only the registry's synchronous
    // lookup within resubmit; leave claims, in-progress tracking and all transitions to Modulith.
    @Around("execution(* org.springframework.modulith.events.core.EventPublicationRepository.findFailedPublications(..))"
            + " && args(criteria)")
    Object selectedRows(ProceedingJoinPoint call, FailedCriteria criteria) throws Throwable {
        if (!selection.isBound()) {
            return call.proceed();
        }
        return jdbc.sql("""
                SELECT id, publication_date, listener_id, event_type, serialized_event,
                       last_resubmission_date, completion_attempts
                FROM event_publication
                WHERE id IN (:ids) AND status = 'FAILED' AND completion_date IS NULL
                ORDER BY publication_date, id LIMIT :limit
                """).param("ids", selection.get()).param("limit", criteria.getMaxItemsToRead())
                .query((rs, index) -> {
                    var last = rs.getTimestamp("last_resubmission_date");
                    return new Selected(rs.getObject("id", UUID.class),
                            read(rs.getString("event_type"), rs.getString("serialized_event")),
                            PublicationTargetIdentifier.of(rs.getString("listener_id")),
                            rs.getTimestamp("publication_date").toInstant(),
                            last == null ? null : last.toInstant(), rs.getInt("completion_attempts"));
                }).list();
    }

    // Registration and cleanup both need the same non-null event identity, even on decode failure.
    private record Unreadable() {}

    private Object read(String type, String payload) {
        try {
            var eventType = Class.forName(type, false, getClass().getClassLoader());
            return Objects.requireNonNull(serializer.deserialize(payload, eventType));
        } catch (ClassNotFoundException | RuntimeException ex) {
            return new Unreadable();
        }
    }

    private record Selected(UUID getIdentifier, Object getEvent, PublicationTargetIdentifier getTargetIdentifier,
                            Instant getPublicationDate, Instant getLastResubmissionDate, int getCompletionAttempts)
            implements TargetEventPublication {

        @Override
        public Status getStatus() {
            return Status.FAILED;
        }

        @Override
        public Optional<Instant> getCompletionDate() {
            return Optional.empty();
        }

        @Override
        public void markCompleted(Instant instant) {
            // Immutable selection snapshot. The JDBC repository persists completion by identifier.
        }
    }
}
