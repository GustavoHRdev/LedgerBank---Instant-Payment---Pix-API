package com.pixbanking.payment.domain.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "ledger_reconciliation_runs")
public class LedgerReconciliationRun {

    @Id
    private UUID id;

    @Column(name = "started_at", nullable = false, updatable = false)
    private Instant startedAt;

    @Column(name = "finished_at")
    private Instant finishedAt;

    @Column(name = "accounts_checked", nullable = false)
    private int accountsChecked;

    @Column(name = "divergences_found", nullable = false)
    private int divergencesFound;

    @Column(nullable = false, length = 20)
    private String status;

    protected LedgerReconciliationRun() {
    }

    public LedgerReconciliationRun(UUID id, Instant startedAt) {
        this.id = id;
        this.startedAt = startedAt;
        this.status = "RUNNING";
    }

    public void complete(Instant finishedAt, int accountsChecked, int divergencesFound) {
        this.finishedAt = finishedAt;
        this.accountsChecked = accountsChecked;
        this.divergencesFound = divergencesFound;
        this.status = "COMPLETED";
    }

    public UUID getId() {
        return id;
    }
}
