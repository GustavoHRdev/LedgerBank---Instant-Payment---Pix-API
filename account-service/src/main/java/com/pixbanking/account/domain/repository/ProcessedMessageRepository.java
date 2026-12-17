package com.pixbanking.account.domain.repository;

import com.pixbanking.account.domain.model.ProcessedMessage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.UUID;

public interface ProcessedMessageRepository extends JpaRepository<ProcessedMessage, UUID> {

    boolean existsByMessageId(String messageId);

    @Modifying
    @Transactional
    @Query(value = """
            delete from processed_messages
            where id in (
                select id
                from processed_messages
                where expires_at <= :now
                order by expires_at asc
                limit :batchSize
            )
            """, nativeQuery = true)
    int deleteExpiredBatch(@Param("now") OffsetDateTime now, @Param("batchSize") int batchSize);
}
