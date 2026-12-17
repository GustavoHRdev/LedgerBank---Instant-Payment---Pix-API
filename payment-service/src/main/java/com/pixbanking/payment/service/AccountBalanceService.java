package com.pixbanking.payment.service;

import com.pixbanking.payment.domain.model.Account;
import com.pixbanking.payment.domain.repository.AccountRepository;
import com.pixbanking.payment.domain.repository.LedgerRepository;
import com.pixbanking.payment.dto.AccountBalanceResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.UUID;

@Service
public class AccountBalanceService {

    private final AccountRepository accountRepository;
    private final LedgerRepository ledgerRepository;

    public AccountBalanceService(AccountRepository accountRepository, LedgerRepository ledgerRepository) {
        this.accountRepository = accountRepository;
        this.ledgerRepository = ledgerRepository;
    }

    /**
     * The payment service owns the authoritative ledger, so balance reads
     * live here instead of in account-service. The latest entry is selected
     * by the monotonic entry_sequence, not by created_at timestamps that can
     * tie within the same transaction.
     */
    @Transactional(readOnly = true)
    public AccountBalanceResponse getBalance(UUID accountId) {
        Account account = accountRepository.findById(accountId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Account not found"));

        BigDecimal balance = ledgerRepository.findLastRunningBalance(accountId)
                .orElseGet(() -> ledgerRepository.calculateBalance(accountId))
                .setScale(4, RoundingMode.UNNECESSARY);

        return new AccountBalanceResponse(accountId, balance, account.getCurrency());
    }
}
