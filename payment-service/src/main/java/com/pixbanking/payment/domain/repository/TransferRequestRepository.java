package com.pixbanking.payment.domain.repository;

import com.pixbanking.payment.domain.model.TransferRequest;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface TransferRequestRepository extends JpaRepository<TransferRequest, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "3000"))
    @Query("select tr from TransferRequest tr where tr.id = :id")
    Optional<TransferRequest> findByIdWithLock(@Param("id") UUID id);

    /**
     * Serializes processing of the same transfer even when a duplicate event
     * arrives with a different RabbitMQ message_id, including the race to
     * create the payment-side transfer row for the first time.
     */
    @Query(value = """
            select 1
            from (select pg_advisory_xact_lock(hashtextextended(:lockKey, 0))) advisory_lock
            """, nativeQuery = true)
    Integer acquireTransferLock(@Param("lockKey") String lockKey);
}
