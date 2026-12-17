package com.pixbanking.payment.domain.repository;

import com.pixbanking.payment.domain.model.LedgerReconciliationRun;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface LedgerReconciliationRunRepository extends JpaRepository<LedgerReconciliationRun, UUID> {
}
