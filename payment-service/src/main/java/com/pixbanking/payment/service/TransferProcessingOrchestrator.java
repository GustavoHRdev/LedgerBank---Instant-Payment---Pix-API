package com.pixbanking.payment.service;

import com.pixbanking.payment.domain.model.PixTransferRequestedEvent;
import com.pixbanking.payment.domain.model.ProcessedMessage;
import com.pixbanking.payment.domain.repository.ProcessedMessageRepository;
import com.pixbanking.payment.infra.config.MessagingProperties;
import com.pixbanking.payment.infra.config.OperationsProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.concurrent.TimeUnit;

@Service
public class TransferProcessingOrchestrator {

    private final ProcessedMessageRepository processedMessageRepository;
    private final TransferLiquidationService transferLiquidationService;
    private final MessagingProperties messagingProperties;
    private final OperationsProperties operationsProperties;
    private final MeterRegistry meterRegistry;

    public TransferProcessingOrchestrator(
            ProcessedMessageRepository processedMessageRepository,
            TransferLiquidationService transferLiquidationService,
            MessagingProperties messagingProperties,
            OperationsProperties operationsProperties,
            MeterRegistry meterRegistry
    ) {
        this.processedMessageRepository = processedMessageRepository;
        this.transferLiquidationService = transferLiquidationService;
        this.messagingProperties = messagingProperties;
        this.operationsProperties = operationsProperties;
        this.meterRegistry = meterRegistry;
    }

    @Transactional
    public void process(String messageId, PixTransferRequestedEvent event) {
        long startedAt = System.nanoTime();
        String outcome = "success";
        try {
            if (processedMessageRepository.existsByMessageId(messageId)) {
                outcome = "duplicate_message";
                meterRegistry.counter("ledgerbank.transfer.processing", "outcome", outcome).increment();
                return;
            }

            try {
                LiquidationResult result = transferLiquidationService.liquidate(event);
                outcome = result.duplicateTerminal() ? "duplicate_terminal" : "success";
                markProcessed(messageId);
            } catch (BusinessRuleException ex) {
                outcome = "business_failure";
                transferLiquidationService.failTransfer(event, ex.getCode());
                markProcessed(messageId);
            }
            meterRegistry.counter("ledgerbank.transfer.processing", "outcome", outcome).increment();
        } catch (RuntimeException ex) {
            outcome = "exception";
            meterRegistry.counter("ledgerbank.transfer.processing", "outcome", outcome).increment();
            throw ex;
        } finally {
            Timer.builder("ledgerbank.transfer.processing.duration")
                    .tag("outcome", outcome)
                    .register(meterRegistry)
                    .record(System.nanoTime() - startedAt, TimeUnit.NANOSECONDS);
        }
    }

    private void markProcessed(String messageId) {
        processedMessageRepository.save(ProcessedMessage.of(
                messageId,
                messagingProperties.consumerName(),
                operationsProperties.processedMessageTtl()
        ));
    }
}
