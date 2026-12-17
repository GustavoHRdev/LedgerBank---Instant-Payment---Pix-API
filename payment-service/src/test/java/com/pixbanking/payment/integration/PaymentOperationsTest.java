package com.pixbanking.payment.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pixbanking.payment.infra.messaging.OutboxPublisher;
import com.pixbanking.payment.service.LedgerReconciliationService;
import com.pixbanking.payment.service.ProcessedMessageCleanupService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.rabbitmq.listener.simple.auto-startup=false"
)
class PaymentOperationsTest {

    private static final UUID ALICE_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID BOB_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID CAROL_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16")
            .withDatabaseName("payment_db")
            .withUsername("pixuser")
            .withPassword("pixpass");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired
    private DataSource dataSource;

    @Autowired
    private TestRestTemplate http;

    @Autowired
    private LedgerReconciliationService reconciliationService;

    @Autowired
    private ProcessedMessageCleanupService cleanupService;

    @MockitoBean
    private OutboxPublisher outboxPublisher;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private JdbcTemplate jdbc;

    @BeforeEach
    void prepareDatabase() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                TRUNCATE TABLE ledger_reconciliation_divergences, ledger_reconciliation_runs,
                    processed_messages, outbox_events, ledger_entries, transfer_requests, pix_keys, accounts
                CASCADE
                """);
        insertAccount(ALICE_ID, "Alice Payer");
        insertAccount(BOB_ID, "Bob Payee");
        insertAccount(CAROL_ID, "Carol Divergent");
    }

    @Test
    void balanceEndpointReadsLatestLedgerEntryBySequence() throws Exception {
        UUID openingTransferId = insertCompletedTransfer(ALICE_ID, "1000.0000");
        UUID debitTransferId = insertCompletedTransfer(ALICE_ID, "150.0000");

        // Same created_at on purpose: entry_sequence must decide which
        // running_balance is the latest one.
        insertLedgerEntry(ALICE_ID, openingTransferId, "CREDIT", "1000.0000", "1000.0000");
        insertLedgerEntry(ALICE_ID, debitTransferId, "DEBIT", "150.0000", "850.0000");

        ResponseEntity<String> aliceBalance = http.getForEntity(
                "/accounts/" + ALICE_ID + "/balance", String.class);
        assertThat(aliceBalance.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode aliceBody = objectMapper.readTree(aliceBalance.getBody());
        assertThat(aliceBody.get("accountId").asText()).isEqualTo(ALICE_ID.toString());
        assertThat(new BigDecimal(aliceBody.get("balance").asText())).isEqualByComparingTo("850.0000");
        assertThat(aliceBody.get("currency").asText()).isEqualTo("BRL");

        ResponseEntity<String> bobBalance = http.getForEntity(
                "/accounts/" + BOB_ID + "/balance", String.class);
        assertThat(bobBalance.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode bobBody = objectMapper.readTree(bobBalance.getBody());
        assertThat(new BigDecimal(bobBody.get("balance").asText())).isEqualByComparingTo("0.0000");

        ResponseEntity<String> unknownBalance = http.getForEntity(
                "/accounts/" + UUID.randomUUID() + "/balance", String.class);
        assertThat(unknownBalance.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void reconciliationRecordsArtificialDivergenceWithoutChangingLedger() {
        UUID aliceTransferId = insertCompletedTransfer(ALICE_ID, "1000.0000");
        insertLedgerEntry(ALICE_ID, aliceTransferId, "CREDIT", "1000.0000", "1000.0000");

        UUID carolTransferId = insertCompletedTransfer(CAROL_ID, "100.0000");
        insertLedgerEntry(CAROL_ID, carolTransferId, "CREDIT", "100.0000", "90.0000");

        LedgerReconciliationService.ReconciliationResult result = reconciliationService.reconcile();

        assertThat(result.accountsChecked()).isEqualTo(3);
        assertThat(result.divergencesFound()).isEqualTo(1);
        assertThat(result.divergences()).hasSize(1);
        LedgerReconciliationService.DivergenceDetail divergence = result.divergences().getFirst();
        assertThat(divergence.accountId()).isEqualTo(CAROL_ID);
        assertThat(divergence.calculatedBalance()).isEqualByComparingTo("100.0000");
        assertThat(divergence.lastRunningBalance()).isEqualByComparingTo("90.0000");
        assertThat(divergence.difference()).isEqualByComparingTo("10.0000");

        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM ledger_reconciliation_runs WHERE id = ? AND status = 'COMPLETED' AND divergences_found = 1",
                Integer.class,
                result.runId()
        )).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM ledger_reconciliation_divergences WHERE run_id = ? AND account_id = ?",
                Integer.class,
                result.runId(), CAROL_ID
        )).isEqualTo(1);

        // Reconciliation is read-only for financial data.
        assertThat(jdbc.queryForObject(
                "SELECT running_balance FROM ledger_entries WHERE account_id = ? ORDER BY entry_sequence DESC LIMIT 1",
                BigDecimal.class,
                CAROL_ID
        )).isEqualByComparingTo("90.0000");

        // The scheduled entry point must run in a transaction too; a
        // self-invocation bypass would leave the run stuck in RUNNING.
        reconciliationService.scheduledReconciliation();
        assertThat(jdbc.queryForObject(
                """
                SELECT COUNT(*)
                FROM ledger_reconciliation_runs
                WHERE status = 'COMPLETED' AND accounts_checked = 3 AND divergences_found = 1
                """,
                Integer.class
        )).isEqualTo(2);

        ResponseEntity<String> prometheus = http.getForEntity("/actuator/prometheus", String.class);
        assertThat(prometheus.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(prometheus.getBody())
                .contains("ledgerbank_ledger_reconciliation_runs_total")
                .contains("ledgerbank_ledger_reconciliation_divergences_total")
                .contains("ledgerbank_ledger_reconciliation_last_divergences");
    }

    @Test
    void cleanupRemovesOnlyExpiredProcessedMessages() {
        insertProcessedMessage("expired-message", "-1 day");
        insertProcessedMessage("recent-message", "+30 days");

        int deleted = cleanupService.cleanupExpiredMessages();

        assertThat(deleted).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM processed_messages WHERE message_id = ?",
                Integer.class,
                "expired-message"
        )).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM processed_messages WHERE message_id = ?",
                Integer.class,
                "recent-message"
        )).isEqualTo(1);
    }

    private void insertAccount(UUID accountId, String ownerName) {
        jdbc.update(
                "INSERT INTO accounts (id, owner_name, status, currency, created_at) VALUES (?, ?, 'ACTIVE', 'BRL', now())",
                accountId, ownerName
        );
    }

    private UUID insertCompletedTransfer(UUID sourceAccountId, String amount) {
        UUID transferId = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO transfer_requests
                    (id, source_account_id, destination_pix_key, amount, currency, status, idempotency_key, created_at, updated_at)
                VALUES (?, ?, 'test', ?, 'BRL', 'COMPLETED', ?, now(), now())
                """,
                transferId, sourceAccountId, new BigDecimal(amount), "test-" + transferId
        );
        return transferId;
    }

    private void insertLedgerEntry(
            UUID accountId,
            UUID transferId,
            String entryType,
            String amount,
            String runningBalance
    ) {
        jdbc.update(
                """
                INSERT INTO ledger_entries
                    (id, account_id, transfer_id, entry_type, amount, running_balance, created_at)
                VALUES (?, ?, ?, ?, ?, ?, TIMESTAMPTZ '2026-01-01 00:00:00+00')
                """,
                UUID.randomUUID(), accountId, transferId, entryType,
                new BigDecimal(amount), new BigDecimal(runningBalance)
        );
    }

    private void insertProcessedMessage(String messageId, String expiresIn) {
        jdbc.update(
                """
                INSERT INTO processed_messages (id, message_id, consumer_name, processed_at, expires_at)
                VALUES (?, ?, 'test-consumer', now(), now() + CAST(? AS interval))
                """,
                UUID.randomUUID(), messageId, expiresIn
        );
    }
}
