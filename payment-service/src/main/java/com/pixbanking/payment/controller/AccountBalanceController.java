package com.pixbanking.payment.controller;

import com.pixbanking.payment.dto.AccountBalanceResponse;
import com.pixbanking.payment.service.AccountBalanceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/accounts")
@Tag(name = "Accounts", description = "Consulta de saldo a partir do ledger do Payment Service")
public class AccountBalanceController {

    private final AccountBalanceService accountBalanceService;

    public AccountBalanceController(AccountBalanceService accountBalanceService) {
        this.accountBalanceService = accountBalanceService;
    }

    @GetMapping("/{accountId}/balance")
    @Operation(
            summary = "Consultar saldo da conta",
            description = "Retorna o último running_balance do ledger autoritativo (payment_db), ordenado por entry_sequence."
    )
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Saldo retornado"),
            @ApiResponse(responseCode = "404", description = "Conta não encontrada")
    })
    public AccountBalanceResponse getBalance(@PathVariable UUID accountId) {
        return accountBalanceService.getBalance(accountId);
    }
}
