package com.pixbanking.payment.domain.repository;

import java.math.BigDecimal;
import java.util.UUID;

public interface LedgerReconciliationRow {

    UUID getAccountId();

    BigDecimal getCalculatedBalance();

    BigDecimal getLastRunningBalance();
}
