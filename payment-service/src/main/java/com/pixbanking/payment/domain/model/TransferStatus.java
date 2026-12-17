package com.pixbanking.payment.domain.model;

public enum TransferStatus {
    PENDING,
    PROCESSING,
    COMPLETED,
    FAILED,
    REVERSED;

    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED || this == REVERSED;
    }
}
