package com.pixbanking.account.domain.repository;

import com.pixbanking.account.domain.model.IdempotencyRecord;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface IdempotencyRecordRepository extends JpaRepository<IdempotencyRecord, UUID> {

    Optional<IdempotencyRecord> findByAccountIdAndIdempotencyKey(UUID accountId, String idempotencyKey);

    /**
     * Serializes concurrent first requests for the same account/key until the
     * surrounding transaction commits or rolls back. The unique constraint on
     * (account_id, idempotency_key) remains the final database guard.
     */
    @Query(value = """
            select 1
            from (select pg_advisory_xact_lock(hashtextextended(:lockKey, 0))) advisory_lock
            """, nativeQuery = true)
    Integer acquireIdempotencyLock(@Param("lockKey") String lockKey);
}
