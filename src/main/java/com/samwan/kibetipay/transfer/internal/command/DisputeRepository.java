package com.samwan.kibetipay.transfer.internal.command;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.NativeQuery;
import org.springframework.data.jpa.repository.Query;

interface DisputeRepository extends JpaRepository<TransferDispute, UUID> {
    // Lock only the caller's transfer, including when no dispute exists yet.
    @NativeQuery("""
            SELECT status = 'COMPLETED' AND journal_id IS NOT NULL AND initiator_id <> recipient_id
                   AND initiator_id NOT LIKE 'system:%' AND recipient_id NOT LIKE 'system:%'
            FROM transfer
            WHERE id = :transferId AND (initiator_id = :actor OR recipient_id = :actor)
            FOR UPDATE
            """)
    Optional<Boolean> lockEligibility(UUID transferId, String actor);

    Optional<TransferDispute> findByOpenedByAndOpenKey(String actor, String key);

    boolean existsByTransferId(UUID transferId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from TransferDispute d where d.id = :id")
    Optional<TransferDispute> findForUpdate(UUID id);

    boolean existsByClaimedByAndClaimKeyAndIdNot(String actor, String key, UUID id);

    boolean existsByResolvedByAndResolveKeyAndIdNot(String actor, String key, UUID id);
}
