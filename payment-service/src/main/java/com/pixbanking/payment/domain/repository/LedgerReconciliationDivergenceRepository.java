package com.pixbanking.payment.domain.repository;

import com.pixbanking.payment.domain.model.LedgerReconciliationDivergence;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface LedgerReconciliationDivergenceRepository
        extends JpaRepository<LedgerReconciliationDivergence, UUID> {
}
