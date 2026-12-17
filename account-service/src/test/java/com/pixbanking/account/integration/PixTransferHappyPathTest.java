package com.pixbanking.account.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

class PixTransferHappyPathTest extends BaseIntegrationTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("transferência válida deve completar e registrar ledger imutável")
    void deveCompletarTransferenciaERegistrarLedger() throws Exception {
        String postBody = postTransfer("happy-path-001", "150.00");
        JsonNode postResponse = objectMapper.readTree(postBody);

        assertThat(postResponse.get("status").asText()).isEqualTo("PENDING");
        String transferId = postResponse.get("transferRequestId").asText();

        await()
                .atMost(10, TimeUnit.SECONDS)
                .pollInterval(500, TimeUnit.MILLISECONDS)
                .untilAsserted(() -> {
                    String statusBody = http.getForObject(transferStatusUrl(transferId), String.class);
                    JsonNode statusResponse = objectMapper.readTree(statusBody);
                    assertThat(statusResponse.get("status").asText()).isEqualTo("COMPLETED");
                    assertThat(statusResponse.get("completedAt").isNull()).isFalse();
                });

        List<Map<String, Object>> entries = paymentJdbc.queryForList(
                "SELECT entry_type, amount, running_balance FROM ledger_entries WHERE transfer_id = ?::uuid ORDER BY created_at",
                transferId
        );

        assertThat(entries).hasSize(2);

        Map<String, Object> debit = entries.stream()
                .filter(entry -> "DEBIT".equals(entry.get("entry_type")))
                .findFirst()
                .orElseThrow();
        Map<String, Object> credit = entries.stream()
                .filter(entry -> "CREDIT".equals(entry.get("entry_type")))
                .findFirst()
                .orElseThrow();

        assertThat(debit.get("amount").toString()).isEqualTo("150.0000");
        assertThat(credit.get("amount").toString()).isEqualTo("150.0000");
        assertThat(debit.get("running_balance").toString()).isEqualTo("850.0000");

        // Balance is authoritative in payment-service, which owns the ledger.
        String balanceBody = http.getForObject(
                paymentBalanceUrl("11111111-1111-1111-1111-111111111111"), String.class);
        JsonNode balanceResponse = objectMapper.readTree(balanceBody);
        assertThat(new BigDecimal(balanceResponse.get("balance").asText()))
                .isEqualByComparingTo("850.0000");
        assertThat(balanceResponse.get("currency").asText()).isEqualTo("BRL");

        // The old account-service balance endpoint read a legacy table that
        // never received liquidation entries, so it no longer exists.
        var removedEndpoint = http.getForEntity(
                "/accounts/11111111-1111-1111-1111-111111111111/balance", String.class);
        assertThat(removedEndpoint.getStatusCode().value()).isEqualTo(404);

        String prometheus = http.getForObject("/actuator/prometheus", String.class);
        assertThat(prometheus).contains("ledgerbank_transfer_requests_total");
    }
}
