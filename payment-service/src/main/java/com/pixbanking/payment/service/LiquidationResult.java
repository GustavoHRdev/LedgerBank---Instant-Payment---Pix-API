package com.pixbanking.payment.service;

import com.pixbanking.payment.domain.model.TransferStatus;

import java.util.UUID;

public record LiquidationResult(
        boolean success,
        UUID debitEntryId,
        UUID creditEntryId,
        String reason,
        boolean duplicateTerminal
) {
    public static LiquidationResult success(UUID debitEntryId, UUID creditEntryId) {
        return new LiquidationResult(true, debitEntryId, creditEntryId, null, false);
    }

    public static LiquidationResult failure(String reason) {
        return new LiquidationResult(false, null, null, reason, false);
    }

    public static LiquidationResult alreadyTerminal(TransferStatus status) {
        return new LiquidationResult(status == TransferStatus.COMPLETED, null, null, status.name(), true);
    }
}
