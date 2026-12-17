package com.pixbanking.account.service;

import com.pixbanking.account.domain.repository.ProcessedMessageRepository;
import com.pixbanking.account.infra.config.OperationsProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;

@Service
public class ProcessedMessageCleanupService {

    private static final Logger log = LoggerFactory.getLogger(ProcessedMessageCleanupService.class);

    private final ProcessedMessageRepository processedMessageRepository;
    private final OperationsProperties properties;
    private final MeterRegistry meterRegistry;

    public ProcessedMessageCleanupService(
            ProcessedMessageRepository processedMessageRepository,
            OperationsProperties properties,
            MeterRegistry meterRegistry
    ) {
        this.processedMessageRepository = processedMessageRepository;
        this.properties = properties;
        this.meterRegistry = meterRegistry;
    }

    @Scheduled(
            initialDelayString = "${app.operations.processed-message-cleanup-initial-delay:PT5M}",
            fixedDelayString = "${app.operations.processed-message-cleanup-delay:PT1H}"
    )
    public void scheduledCleanup() {
        cleanupExpiredMessages();
    }

    public int cleanupExpiredMessages() {
        int totalDeleted = 0;
        for (int batch = 0; batch < properties.processedMessageCleanupMaxBatches(); batch++) {
            int deleted = processedMessageRepository.deleteExpiredBatch(
                    OffsetDateTime.now(),
                    properties.processedMessageCleanupBatchSize()
            );
            totalDeleted += deleted;
            if (deleted < properties.processedMessageCleanupBatchSize()) {
                break;
            }
        }
        if (totalDeleted > 0) {
            meterRegistry.counter("ledgerbank.processed_messages.cleaned").increment(totalDeleted);
            log.info("processed_messages_cleanup deleted={} ttl={}", totalDeleted, properties.processedMessageTtl());
        }
        return totalDeleted;
    }
}
