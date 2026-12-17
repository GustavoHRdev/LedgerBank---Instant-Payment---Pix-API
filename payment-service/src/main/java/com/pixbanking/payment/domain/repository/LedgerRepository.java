package com.pixbanking.payment.domain.repository;

import com.pixbanking.payment.domain.model.LedgerEntry;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface LedgerRepository extends JpaRepository<LedgerEntry, UUID> {

    boolean existsByTransferIdAndEntryType(UUID transferId, LedgerEntry.EntryType entryType);

    @Query(value = """
            select coalesce(sum(case
                when le.entry_type in ('CREDIT', 'REVERSAL_CREDIT') then le.amount
                when le.entry_type in ('DEBIT', 'REVERSAL_DEBIT') then -le.amount
            end), 0.0000)
            from ledger_entries le
            where le.account_id = :accountId
            """, nativeQuery = true)
    BigDecimal calculateBalance(@Param("accountId") UUID accountId);

    @Query(value = """
            select le.running_balance
            from ledger_entries le
            where le.account_id = :accountId
            order by le.entry_sequence desc
            limit 1
            """, nativeQuery = true)
    Optional<BigDecimal> findLastRunningBalance(@Param("accountId") UUID accountId);

    @Query(value = """
            select
                a.id as "accountId",
                coalesce(sum(case
                    when le.entry_type in ('CREDIT', 'REVERSAL_CREDIT') then le.amount
                    when le.entry_type in ('DEBIT', 'REVERSAL_DEBIT') then -le.amount
                end), 0.0000) as "calculatedBalance",
                (
                    select latest.running_balance
                    from ledger_entries latest
                    where latest.account_id = a.id
                    order by latest.entry_sequence desc
                    limit 1
                ) as "lastRunningBalance"
            from accounts a
            left join ledger_entries le on le.account_id = a.id
            group by a.id
            order by a.id
            """, nativeQuery = true)
    List<LedgerReconciliationRow> findReconciliationRows();
}
