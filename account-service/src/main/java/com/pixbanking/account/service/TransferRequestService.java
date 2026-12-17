package com.pixbanking.account.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pixbanking.account.domain.model.Account;
import com.pixbanking.account.domain.model.IdempotencyRecord;
import com.pixbanking.account.domain.model.OutboxEvent;
import com.pixbanking.account.domain.model.OutboxEventStatus;
import com.pixbanking.account.domain.model.OutboxEventType;
import com.pixbanking.account.domain.model.PixTransferRequestedEvent;
import com.pixbanking.account.domain.model.TransferRequest;
import com.pixbanking.account.domain.model.TransferRequestStatus;
import com.pixbanking.account.domain.repository.AccountRepository;
import com.pixbanking.account.domain.repository.IdempotencyRecordRepository;
import com.pixbanking.account.domain.repository.OutboxEventRepository;
import com.pixbanking.account.domain.repository.TransferRequestRepository;
import com.pixbanking.account.dto.CreateTransferRequest;
import com.pixbanking.account.dto.TransferCreatedResponse;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.UUID;

@Service
public class TransferRequestService {

    private final AccountRepository accountRepository;
    private final TransferRequestRepository transferRequestRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final IdempotencyRecordRepository idempotencyRecordRepository;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    public TransferRequestService(
            AccountRepository accountRepository,
            TransferRequestRepository transferRequestRepository,
            OutboxEventRepository outboxEventRepository,
            IdempotencyRecordRepository idempotencyRecordRepository,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry
    ) {
        this.accountRepository = accountRepository;
        this.transferRequestRepository = transferRequestRepository;
        this.outboxEventRepository = outboxEventRepository;
        this.idempotencyRecordRepository = idempotencyRecordRepository;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
    }

    @Transactional
    public TransferCreatedResponse createTransferRequest(String idempotencyKey, CreateTransferRequest request) {
        validateIdempotencyKey(idempotencyKey);
        Account account = accountRepository.findById(request.sourceAccountId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Source account not found"));

        String normalizedPixKey = request.destinationPixKey().trim();
        String normalizedCurrency = request.currency().trim().toUpperCase();
        BigDecimal normalizedAmount;
        try {
            normalizedAmount = request.amount().setScale(4, RoundingMode.UNNECESSARY);
        } catch (ArithmeticException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Amount must have up to 4 decimal places");
        }

        validateCurrency(normalizedCurrency, account.getCurrency());

        String requestHash = sha256(normalizeRequest(
                request.sourceAccountId(),
                normalizedPixKey,
                normalizedAmount,
                normalizedCurrency
        ));

        // Serialize the check-and-create sequence for this account/key. A
        // concurrent replay waits for the first transaction, then observes
        // its committed idempotency record instead of racing the unique key.
        idempotencyRecordRepository.acquireIdempotencyLock(request.sourceAccountId() + ":" + idempotencyKey);

        IdempotencyRecord existingRecord = idempotencyRecordRepository
                .findByAccountIdAndIdempotencyKey(request.sourceAccountId(), idempotencyKey)
                .orElse(null);

        if (existingRecord != null) {
            if (!existingRecord.getRequestHash().equals(requestHash)) {
                meterRegistry.counter("ledgerbank.transfer.requests", "outcome", "conflict").increment();
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Idempotency key already used with a different payload");
            }
            TransferRequest existingTransfer = transferRequestRepository.findById(existingRecord.getTransferRequestId())
                    .orElseThrow(() -> new IllegalStateException("Transfer linked to idempotency key was not found"));
            meterRegistry.counter("ledgerbank.transfer.requests", "outcome", "replayed").increment();
            return toResponse(existingTransfer);
        }

        UUID transferRequestId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();
        TransferRequest transferRequest = new TransferRequest(
                transferRequestId,
                request.sourceAccountId(),
                normalizedPixKey,
                normalizedAmount,
                normalizedCurrency,
                TransferRequestStatus.PENDING,
                idempotencyKey,
                requestHash,
                now,
                now,
                null,
                null
        );

        transferRequestRepository.save(transferRequest);

        TransferCreatedResponse response = toResponse(transferRequest);

        outboxEventRepository.save(new OutboxEvent(
                UUID.randomUUID(),
                transferRequestId,
                "TransferRequest",
                OutboxEventType.PIX_TRANSFER_REQUESTED,
                serialize(new PixTransferRequestedEvent(
                        transferRequestId,
                        request.sourceAccountId(),
                        normalizedPixKey,
                        normalizedAmount.toPlainString(),
                        normalizedCurrency,
                        idempotencyKey,
                        now
                )),
                OutboxEventStatus.PENDING,
                now,
                null
        ));

        idempotencyRecordRepository.save(new IdempotencyRecord(
                UUID.randomUUID(),
                request.sourceAccountId(),
                idempotencyKey,
                requestHash,
                transferRequestId,
                serialize(response),
                TransferRequestStatus.PENDING.name(),
                now
        ));

        meterRegistry.counter("ledgerbank.transfer.requests", "outcome", "created").increment();
        return response;
    }

    private void validateIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Idempotency-Key must contain between 1 and 128 characters"
            );
        }
    }

    private TransferCreatedResponse toResponse(TransferRequest transferRequest) {
        return new TransferCreatedResponse(transferRequest.getId(), transferRequest.getStatus().name());
    }

    private void validateCurrency(String requestCurrency, String accountCurrency) {
        if (!accountCurrency.equals(requestCurrency)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Currency mismatch");
        }
    }

    private String normalizeRequest(UUID sourceAccountId, String destinationPixKey, BigDecimal amount, String currency) {
        return sourceAccountId + "|" +
                destinationPixKey + "|" +
                amount.toPlainString() + "|" +
                currency;
    }

    private String sha256(String payload) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private String serialize(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize payload", e);
        }
    }

}
