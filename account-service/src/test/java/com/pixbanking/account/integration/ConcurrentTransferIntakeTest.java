package com.pixbanking.account.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class ConcurrentTransferIntakeTest extends BaseIntegrationTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("requisições simultâneas com mesma chave e payload retornam a mesma transferência")
    void concurrentRequestsWithSameKeyAndPayloadReturnSameTransfer() throws Exception {
        int requestCount = 8;
        CountDownLatch ready = new CountDownLatch(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ResponseEntity<String>>> futures = new ArrayList<>();

        try (ExecutorService executor = Executors.newFixedThreadPool(requestCount)) {
            for (int i = 0; i < requestCount; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Concurrent requests were not released");
                    }
                    return postTransferResponse("concurrent-intake-001", "150.00");
                }));
            }

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<ResponseEntity<String>> responses = new ArrayList<>();
            for (Future<ResponseEntity<String>> future : futures) {
                responses.add(future.get(20, TimeUnit.SECONDS));
            }

            assertThat(responses).allSatisfy(response ->
                    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED));

            List<String> transferIds = new ArrayList<>();
            for (ResponseEntity<String> response : responses) {
                JsonNode body = objectMapper.readTree(response.getBody());
                transferIds.add(body.get("transferRequestId").asText());
            }
            assertThat(transferIds).hasSize(requestCount);
            assertThat(transferIds.stream().distinct()).hasSize(1);
        }

        String transferId = accountJdbc.queryForObject(
                "SELECT id::text FROM transfer_requests WHERE idempotency_key = ?",
                String.class,
                "concurrent-intake-001"
        );
        assertThat(countAccount("SELECT COUNT(*) FROM transfer_requests WHERE idempotency_key = ?",
                "concurrent-intake-001")).isEqualTo(1);
        assertThat(countAccount("SELECT COUNT(*) FROM idempotency_records WHERE idempotency_key = ?",
                "concurrent-intake-001")).isEqualTo(1);
        assertThat(countAccount("SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ?::uuid",
                transferId)).isEqualTo(1);

        await()
                .atMost(10, TimeUnit.SECONDS)
                .pollInterval(500, TimeUnit.MILLISECONDS)
                .untilAsserted(() -> {
                    JsonNode statusResponse = objectMapper.readTree(
                            http.getForObject(transferStatusUrl(transferId), String.class));
                    assertThat(statusResponse.get("status").asText()).isEqualTo("COMPLETED");
                });

        Integer ledgerEntries = paymentJdbc.queryForObject(
                "SELECT COUNT(*) FROM ledger_entries WHERE transfer_id = ?::uuid",
                Integer.class,
                transferId
        );
        assertThat(ledgerEntries).isEqualTo(2);

        ResponseEntity<String> conflictingPayload = postTransferResponse("concurrent-intake-001", "151.00");
        assertThat(conflictingPayload.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(countAccount("SELECT COUNT(*) FROM transfer_requests WHERE idempotency_key = ?",
                "concurrent-intake-001")).isEqualTo(1);
        assertThat(countAccount("SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ?::uuid",
                transferId)).isEqualTo(1);
    }

    private ResponseEntity<String> postTransferResponse(String idempotencyKey, String amount) {
        String payload = """
                {
                  "sourceAccountId": "11111111-1111-1111-1111-111111111111",
                  "destinationPixKey": "bob@example.com",
                  "amount": "%s",
                  "currency": "BRL"
                }
                """.formatted(amount);

        HttpHeaders headers = new HttpHeaders();
        headers.set("Idempotency-Key", idempotencyKey);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return http.exchange(
                transferUrl(),
                HttpMethod.POST,
                new HttpEntity<>(payload, headers),
                String.class
        );
    }

    private int countAccount(String sql, Object parameter) {
        Integer count = accountJdbc.queryForObject(sql, Integer.class, parameter);
        return count == null ? 0 : count;
    }
}
