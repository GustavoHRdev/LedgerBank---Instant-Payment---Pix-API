package com.pixbanking.payment.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pixbanking.payment.domain.model.LedgerEntry;
import com.pixbanking.payment.domain.model.OutboxEvent;
import com.pixbanking.payment.domain.model.TransferRequest;
import com.pixbanking.payment.domain.repository.AccountRepository;
import com.pixbanking.payment.domain.repository.LedgerRepository;
import com.pixbanking.payment.domain.repository.OutboxEventRepository;
import com.pixbanking.payment.domain.repository.TransferRequestRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Service
public class TransferCompensationService {

    private final AccountRepository accountRepository;
    private final LedgerRepository ledgerRepository;
    private final TransferRequestRepository transferRequestRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    public TransferCompensationService(
            AccountRepository accountRepository,
            LedgerRepository ledgerRepository,
            TransferRequestRepository transferRequestRepository,
            OutboxEventRepository outboxEventRepository,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry
    ) {
        this.accountRepository = accountRepository;
        this.ledgerRepository = ledgerRepository;
        this.transferRequestRepository = transferRequestRepository;
        this.outboxEventRepository = outboxEventRepository;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
    }

    @Transactional
    public void reverse(UUID transferId, UUID payerAccountId, BigDecimal amount) {
        transferRequestRepository.acquireTransferLock(transferId.toString());
        TransferRequest transfer = transferRequestRepository.findByIdWithLock(transferId)
                .orElseThrow(() -> new IllegalArgumentException("Transfer not found: " + transferId));

        if (transfer.getStatus().isTerminal()
                || !ledgerRepository.existsByTransferIdAndEntryType(transferId, LedgerEntry.EntryType.DEBIT)
                || ledgerRepository.existsByTransferIdAndEntryType(transferId, LedgerEntry.EntryType.REVERSAL_CREDIT)) {
            meterRegistry.counter("ledgerbank.liquidation", "outcome", "duplicate_terminal").increment();
            return;
        }

        accountRepository.findByIdWithLock(payerAccountId)
                .orElseThrow(() -> new IllegalArgumentException("Payer account not found: " + payerAccountId));

        BigDecimal currentBalance = ledgerRepository.findLastRunningBalance(payerAccountId)
                .orElseGet(() -> ledgerRepository.calculateBalance(payerAccountId).setScale(4, RoundingMode.UNNECESSARY));
        BigDecimal restoredBalance = currentBalance.add(amount);

        LedgerEntry reversalEntry = LedgerEntry.of(
                payerAccountId,
                transferId,
                LedgerEntry.EntryType.REVERSAL_CREDIT,
                amount,
                restoredBalance
        );
        ledgerRepository.saveAndFlush(reversalEntry);

        transfer.markReversed("CREDIT_STEP_FAILED", Instant.now());
        outboxEventRepository.save(OutboxEvent.of(
                "TRANSFER",
                transferId,
                "PIX_TRANSFER_REVERSED",
                Map.of(
                        "transferId", transferId,
                        "payerAccountId", payerAccountId,
                        "amount", amount.toPlainString(),
                        "reversalLedgerId", reversalEntry.getId(),
                        "reason", "CREDIT_STEP_FAILED"
                ),
                objectMapper
        ));
        meterRegistry.counter("ledgerbank.liquidation", "outcome", "reversed").increment();
    }
}
