package com.pixbanking.payment.domain.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Duration;
import java.time.Instant;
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
    private Instant processedAt;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private Instant expiresAt;

    protected ProcessedMessage() {
    }

    public static ProcessedMessage of(String messageId, String consumerName, Duration ttl) {
        Instant now = Instant.now();
        return new ProcessedMessage(UUID.randomUUID(), messageId, consumerName, now, now.plus(ttl));
    }

    public ProcessedMessage(
            UUID id,
            String messageId,
            String consumerName,
            Instant processedAt,
            Instant expiresAt
    ) {
        this.id = id;
        this.messageId = messageId;
        this.consumerName = consumerName;
        this.processedAt = processedAt;
        this.expiresAt = expiresAt;
    }
}
