package com.pixbanking.payment.domain.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "ledger_reconciliation_divergences")
public class LedgerReconciliationDivergence {

    @Id
    private UUID id;

    @Column(name = "run_id", nullable = false, updatable = false)
    private UUID runId;

    @Column(name = "account_id", nullable = false, updatable = false)
    private UUID accountId;

    @Column(name = "calculated_balance", nullable = false, precision = 19, scale = 4, updatable = false)
    private BigDecimal calculatedBalance;

    @Column(name = "last_running_balance", nullable = false, precision = 19, scale = 4, updatable = false)
    private BigDecimal lastRunningBalance;

    @Column(nullable = false, precision = 19, scale = 4, updatable = false)
    private BigDecimal difference;

    @Column(name = "detected_at", nullable = false, updatable = false)
    private Instant detectedAt;

    protected LedgerReconciliationDivergence() {
    }

    public LedgerReconciliationDivergence(
            UUID id,
            UUID runId,
            UUID accountId,
            BigDecimal calculatedBalance,
            BigDecimal lastRunningBalance,
            BigDecimal difference,
            Instant detectedAt
    ) {
        this.id = id;
        this.runId = runId;
        this.accountId = accountId;
        this.calculatedBalance = calculatedBalance;
        this.lastRunningBalance = lastRunningBalance;
        this.difference = difference;
        this.detectedAt = detectedAt;
    }
}
