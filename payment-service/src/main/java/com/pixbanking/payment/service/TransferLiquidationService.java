package com.pixbanking.payment.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pixbanking.payment.domain.model.Account;
import com.pixbanking.payment.domain.model.AccountStatus;
import com.pixbanking.payment.domain.model.LedgerEntry;
import com.pixbanking.payment.domain.model.OutboxEvent;
import com.pixbanking.payment.domain.model.PixKey;
import com.pixbanking.payment.domain.model.PixTransferRequestedEvent;
import com.pixbanking.payment.domain.model.TransferRequest;
import com.pixbanking.payment.domain.model.TransferStatus;
import com.pixbanking.payment.domain.repository.AccountRepository;
import com.pixbanking.payment.domain.repository.LedgerRepository;
import com.pixbanking.payment.domain.repository.OutboxEventRepository;
import com.pixbanking.payment.domain.repository.PixKeyRepository;
import com.pixbanking.payment.domain.repository.TransferRequestRepository;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

@Service
public class TransferLiquidationService {

    private final AccountRepository accountRepository;
    private final PixKeyRepository pixKeyRepository;
    private final LedgerRepository ledgerRepository;
    private final TransferRequestRepository transferRequestRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    @PersistenceContext
    private EntityManager entityManager;

    public TransferLiquidationService(
            AccountRepository accountRepository,
            PixKeyRepository pixKeyRepository,
            LedgerRepository ledgerRepository,
            TransferRequestRepository transferRequestRepository,
            OutboxEventRepository outboxEventRepository,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry
    ) {
        this.accountRepository = accountRepository;
        this.pixKeyRepository = pixKeyRepository;
        this.ledgerRepository = ledgerRepository;
        this.transferRequestRepository = transferRequestRepository;
        this.outboxEventRepository = outboxEventRepository;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
    }

    @Transactional
    public LiquidationResult liquidate(PixTransferRequestedEvent event) {
        transferRequestRepository.acquireTransferLock(event.transferRequestId().toString());

        TransferRequest existingTransfer = transferRequestRepository
                .findByIdWithLock(event.transferRequestId())
                .orElse(null);
        if (existingTransfer != null && existingTransfer.getStatus().isTerminal()) {
            meterRegistry.counter("ledgerbank.liquidation", "outcome", "duplicate_terminal").increment();
            return LiquidationResult.alreadyTerminal(existingTransfer.getStatus());
        }

        Account payerSnapshot = accountRepository.findById(event.sourceAccountId())
                .orElseThrow(() -> new BusinessRuleException("PAYER_ACCOUNT_NOT_FOUND", "Payer account not found"));

        TransferRequest transfer = existingTransfer != null ? existingTransfer : createTransfer(event);
        transfer.markProcessing(Instant.now());

        if (payerSnapshot.getStatus() != AccountStatus.ACTIVE) {
            return failTransfer(transfer, "PAYER_ACCOUNT_INACTIVE");
        }
        if (!payerSnapshot.getCurrency().equals(event.currency())) {
            return failTransfer(transfer, "PAYER_CURRENCY_MISMATCH");
        }

        PixKey payeeKey = pixKeyRepository.findByValueAndActiveTrue(event.destinationPixKey())
                .orElseThrow(() -> new BusinessRuleException("PIX_KEY_NOT_FOUND", "Destination PIX key not found"));

        Map<UUID, Account> lockedAccounts = lockAccounts(event.sourceAccountId(), payeeKey.getAccountId());
        Account payer = lockedAccounts.get(event.sourceAccountId());
        Account payee = lockedAccounts.get(payeeKey.getAccountId());

        // Revalidate after acquiring the row locks: account state may have
        // changed between the snapshot lookup and lock acquisition.
        if (payer.getStatus() != AccountStatus.ACTIVE) {
            return failTransfer(transfer, "PAYER_ACCOUNT_INACTIVE");
        }
        if (!payer.getCurrency().equals(event.currency())) {
            return failTransfer(transfer, "PAYER_CURRENCY_MISMATCH");
        }
        if (payee.getStatus() != AccountStatus.ACTIVE) {
            throw new BusinessRuleException("PAYEE_ACCOUNT_INACTIVE", "Payee account inactive");
        }
        if (!payee.getCurrency().equals(event.currency())) {
            throw new BusinessRuleException("PAYEE_CURRENCY_MISMATCH", "Payee currency mismatch");
        }

        BigDecimal amount = parseAmount(event.amount());
        if (amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessRuleException("INVALID_AMOUNT", "Transfer amount must be positive");
        }

        BigDecimal payerBalance = currentBalance(payer.getId());
        if (payerBalance.compareTo(amount) < 0) {
            return failTransfer(transfer, "INSUFFICIENT_BALANCE");
        }

        boolean selfTransfer = payer.getId().equals(payee.getId());
        BigDecimal payerNewBalance = payerBalance.subtract(amount);
        // In a self-transfer the credit lands on the same account, so it
        // must start from the post-debit balance and preserve the total.
        BigDecimal payeeBalance = selfTransfer ? payerNewBalance : currentBalance(payee.getId());
        BigDecimal payeeNewBalance = payeeBalance.add(amount);

        LedgerEntry debitEntry = LedgerEntry.of(
                payer.getId(),
                event.transferRequestId(),
                LedgerEntry.EntryType.DEBIT,
                amount,
                payerNewBalance
        );
        // Flush before the credit so entry_sequence reflects debit-then-credit
        // even when both entries share the same created_at timestamp.
        ledgerRepository.saveAndFlush(debitEntry);

        LedgerEntry creditEntry = LedgerEntry.of(
                payee.getId(),
                event.transferRequestId(),
                LedgerEntry.EntryType.CREDIT,
                amount,
                payeeNewBalance
        );
        ledgerRepository.saveAndFlush(creditEntry);

        Instant completedAt = Instant.now();
        transfer.markCompleted(completedAt);
        outboxEventRepository.save(OutboxEvent.of(
                "TRANSFER",
                event.transferRequestId(),
                "PIX_TRANSFER_COMPLETED",
                Map.of(
                        "transferId", event.transferRequestId(),
                        "debitEntryId", debitEntry.getId(),
                        "creditEntryId", creditEntry.getId(),
                        "amount", amount.toPlainString(),
                        "currency", event.currency(),
                        "completedAt", completedAt.toString()
                ),
                objectMapper
        ));

        meterRegistry.counter("ledgerbank.liquidation", "outcome", "completed").increment();
        return LiquidationResult.success(debitEntry.getId(), creditEntry.getId());
    }

    @Transactional
    public LiquidationResult failTransfer(PixTransferRequestedEvent event, String reason) {
        transferRequestRepository.acquireTransferLock(event.transferRequestId().toString());

        TransferRequest existingTransfer = transferRequestRepository
                .findByIdWithLock(event.transferRequestId())
                .orElse(null);
        if (existingTransfer != null) {
            return failTransfer(existingTransfer, reason);
        }

        if (!accountRepository.existsById(event.sourceAccountId())) {
            // transfer_requests.source_account_id is a foreign key, so a
            // payment-side row cannot be created for an unknown payer. The
            // failed outbox event still lets account-service close the
            // transfer as FAILED instead of retrying the message forever.
            saveFailedOutboxEvent(event.transferRequestId(), reason);
            meterRegistry.counter("ledgerbank.liquidation", "outcome", "failed", "reason", reason).increment();
            return LiquidationResult.failure(reason);
        }

        return failTransfer(createTransfer(event), reason);
    }

    @Transactional
    public LiquidationResult failTransfer(TransferRequest transfer, String reason) {
        if (transfer.getStatus().isTerminal()) {
            meterRegistry.counter("ledgerbank.liquidation", "outcome", "duplicate_terminal").increment();
            return LiquidationResult.alreadyTerminal(transfer.getStatus());
        }

        Instant failedAt = Instant.now();
        transfer.markFailed(reason, failedAt);
        saveFailedOutboxEvent(transfer.getId(), reason, failedAt);
        meterRegistry.counter("ledgerbank.liquidation", "outcome", "failed", "reason", reason).increment();
        return LiquidationResult.failure(reason);
    }

    private void saveFailedOutboxEvent(UUID transferId, String reason) {
        saveFailedOutboxEvent(transferId, reason, Instant.now());
    }

    private void saveFailedOutboxEvent(UUID transferId, String reason, Instant failedAt) {
        outboxEventRepository.save(OutboxEvent.of(
                "TRANSFER",
                transferId,
                "PIX_TRANSFER_FAILED",
                Map.of(
                        "transferId", transferId,
                        "reason", reason,
                        "failedAt", failedAt.toString()
                ),
                objectMapper
        ));
    }

    private Map<UUID, Account> lockAccounts(UUID payerAccountId, UUID payeeAccountId) {
        // Always lock in the same canonical order, regardless of transfer
        // direction, so opposite-direction transfers cannot deadlock. A
        // self-transfer locks its single account once.
        List<UUID> accountIds = Stream.of(payerAccountId, payeeAccountId)
                .distinct()
                .sorted(Comparator.comparing(UUID::toString))
                .toList();

        Map<UUID, Account> lockedAccounts = new LinkedHashMap<>();
        for (UUID accountId : accountIds) {
            Account account = accountRepository.findByIdWithLock(accountId)
                    .orElseThrow(() -> new BusinessRuleException(
                            accountId.equals(payerAccountId) ? "PAYER_ACCOUNT_NOT_FOUND" : "PAYEE_ACCOUNT_NOT_FOUND",
                            "Account not found: " + accountId
                    ));
            // The payer may already be in the persistence context from the
            // snapshot lookup; refresh under the row lock so status/currency
            // revalidation reads committed database state.
            entityManager.refresh(account);
            lockedAccounts.put(accountId, account);
        }
        return lockedAccounts;
    }

    private TransferRequest createTransfer(PixTransferRequestedEvent event) {
        return transferRequestRepository.save(new TransferRequest(
                event.transferRequestId(),
                event.sourceAccountId(),
                event.destinationPixKey(),
                parseAmount(event.amount()),
                event.currency(),
                TransferStatus.PENDING,
                null,
                event.idempotencyKey(),
                event.createdAt().toInstant(),
                Instant.now()
        ));
    }

    private BigDecimal currentBalance(UUID accountId) {
        return ledgerRepository.findLastRunningBalance(accountId)
                .orElseGet(() -> ledgerRepository.calculateBalance(accountId).setScale(4, RoundingMode.UNNECESSARY));
    }

    private BigDecimal parseAmount(String value) {
        return new BigDecimal(value).setScale(4, RoundingMode.UNNECESSARY);
    }
}
