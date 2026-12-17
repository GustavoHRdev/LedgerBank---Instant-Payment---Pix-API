package com.pixbanking.payment.service;

import com.pixbanking.payment.domain.model.LedgerReconciliationDivergence;
import com.pixbanking.payment.domain.model.LedgerReconciliationRun;
import com.pixbanking.payment.domain.repository.LedgerReconciliationDivergenceRepository;
import com.pixbanking.payment.domain.repository.LedgerReconciliationRow;
import com.pixbanking.payment.domain.repository.LedgerReconciliationRunRepository;
import com.pixbanking.payment.domain.repository.LedgerRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

@Service
public class LedgerReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(LedgerReconciliationService.class);

    private final LedgerRepository ledgerRepository;
    private final LedgerReconciliationRunRepository runRepository;
    private final LedgerReconciliationDivergenceRepository divergenceRepository;
    private final MeterRegistry meterRegistry;
    private final AtomicInteger lastDivergences = new AtomicInteger();

    public LedgerReconciliationService(
            LedgerRepository ledgerRepository,
            LedgerReconciliationRunRepository runRepository,
            LedgerReconciliationDivergenceRepository divergenceRepository,
            MeterRegistry meterRegistry
    ) {
        this.ledgerRepository = ledgerRepository;
        this.runRepository = runRepository;
        this.divergenceRepository = divergenceRepository;
        this.meterRegistry = meterRegistry;
        meterRegistry.gauge("ledgerbank.ledger.reconciliation.last_divergences", lastDivergences);
    }

    @Scheduled(
            initialDelayString = "${app.operations.ledger-reconciliation-initial-delay:PT1H}",
            fixedDelayString = "${app.operations.ledger-reconciliation-delay:PT6H}"
    )
    @Transactional
    public void scheduledReconciliation() {
        // Transactional on the scheduled entry point as well: calling
        // reconcile() from here is a self-invocation and would otherwise
        // bypass its @Transactional proxy, leaving runs stuck in RUNNING.
        reconcile();
    }

    /**
     * Compares, per account, the signed sum of ledger entries with the
     * latest running_balance (by entry_sequence). Divergences are recorded
     * for audit and metrics; financial data is never corrected automatically.
     */
    @Transactional
    public ReconciliationResult reconcile() {
        Instant startedAt = Instant.now();
        LedgerReconciliationRun run = runRepository.saveAndFlush(
                new LedgerReconciliationRun(UUID.randomUUID(), startedAt));

        List<LedgerReconciliationRow> rows = ledgerRepository.findReconciliationRows();
        List<DivergenceDetail> divergences = new ArrayList<>();

        for (LedgerReconciliationRow row : rows) {
            BigDecimal calculatedBalance = scale(row.getCalculatedBalance());
            BigDecimal lastRunningBalance = row.getLastRunningBalance() == null
                    ? BigDecimal.ZERO.setScale(4, RoundingMode.UNNECESSARY)
                    : scale(row.getLastRunningBalance());
            BigDecimal difference = calculatedBalance.subtract(lastRunningBalance);

            if (difference.compareTo(BigDecimal.ZERO) != 0) {
                DivergenceDetail detail = new DivergenceDetail(
                        row.getAccountId(), calculatedBalance, lastRunningBalance, difference);
                divergences.add(detail);
                divergenceRepository.save(new LedgerReconciliationDivergence(
                        UUID.randomUUID(),
                        run.getId(),
                        detail.accountId(),
                        detail.calculatedBalance(),
                        detail.lastRunningBalance(),
                        detail.difference(),
                        Instant.now()
                ));
                log.warn(
                        "ledger_reconciliation_divergence runId={} accountId={} calculatedBalance={} lastRunningBalance={} difference={}",
                        run.getId(),
                        detail.accountId(),
                        detail.calculatedBalance(),
                        detail.lastRunningBalance(),
                        detail.difference()
                );
            }
        }

        run.complete(Instant.now(), rows.size(), divergences.size());
        lastDivergences.set(divergences.size());
        meterRegistry.counter(
                "ledgerbank.ledger.reconciliation.runs",
                "outcome", divergences.isEmpty() ? "clean" : "diverged"
        ).increment();
        if (!divergences.isEmpty()) {
            meterRegistry.counter("ledgerbank.ledger.reconciliation.divergences")
                    .increment(divergences.size());
        }
        log.info(
                "ledger_reconciliation_completed runId={} accountsChecked={} divergencesFound={}",
                run.getId(), rows.size(), divergences.size()
        );

        return new ReconciliationResult(run.getId(), rows.size(), divergences.size(), List.copyOf(divergences));
    }

    private BigDecimal scale(BigDecimal value) {
        return value.setScale(4, RoundingMode.UNNECESSARY);
    }

    public record ReconciliationResult(
            UUID runId,
            int accountsChecked,
            int divergencesFound,
            List<DivergenceDetail> divergences
    ) {
    }

    public record DivergenceDetail(
            UUID accountId,
            BigDecimal calculatedBalance,
            BigDecimal lastRunningBalance,
            BigDecimal difference
    ) {
    }
}
