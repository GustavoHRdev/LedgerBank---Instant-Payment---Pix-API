package com.pixbanking.account.domain.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@Table(name = "processed_messages")
public class ProcessedMessage {

    @Id
    private UUID id;

    @Column(name = "message_id", nullable = false, unique = true, length = 100)
    private String messageId;

    @Column(name = "consumer_name", nullable = false, length = 100)
    private String consumerName;

    @Column(name = "processed_at", nullable = false, updatable = false)
    private OffsetDateTime processedAt;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private OffsetDateTime expiresAt;

    protected ProcessedMessage() {
    }

    public static ProcessedMessage of(String messageId, String consumerName, Duration ttl) {
        OffsetDateTime now = OffsetDateTime.now();
        return new ProcessedMessage(UUID.randomUUID(), messageId, consumerName, now, now.plus(ttl));
    }

    public ProcessedMessage(
            UUID id,
            String messageId,
            String consumerName,
            OffsetDateTime processedAt,
            OffsetDateTime expiresAt
    ) {
        this.id = id;
        this.messageId = messageId;
        this.consumerName = consumerName;
        this.processedAt = processedAt;
        this.expiresAt = expiresAt;
    }
}
