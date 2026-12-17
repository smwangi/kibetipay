package com.samwan.kibetipay.transfer.internal.command;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

interface ReversalRepository extends JpaRepository<TransferReversal, UUID> {
    Optional<TransferReversal> findByRequestedByAndRequestKey(String actor, String key);

    boolean existsByTransferIdAndStatusNot(UUID transferId, TransferReversal.Status status);

    boolean existsByDecidedByAndDecisionKeyAndIdNot(String actor, String key, UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from TransferReversal r where r.id = :id")
    Optional<TransferReversal> findForUpdate(UUID id);
}
