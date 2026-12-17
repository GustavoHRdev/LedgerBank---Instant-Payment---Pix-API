package com.pixbanking.payment.infra.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "app.operations")
public record OperationsProperties(
        Duration processedMessageTtl,
        int processedMessageCleanupBatchSize,
        int processedMessageCleanupMaxBatches
) {
    public OperationsProperties {
        if (processedMessageTtl == null || processedMessageTtl.isZero() || processedMessageTtl.isNegative()) {
            throw new IllegalArgumentException("app.operations.processed-message-ttl must be positive");
        }
        if (processedMessageCleanupBatchSize <= 0) {
            throw new IllegalArgumentException("app.operations.processed-message-cleanup-batch-size must be positive");
        }
        if (processedMessageCleanupMaxBatches <= 0) {
            throw new IllegalArgumentException("app.operations.processed-message-cleanup-max-batches must be positive");
        }
    }
}
