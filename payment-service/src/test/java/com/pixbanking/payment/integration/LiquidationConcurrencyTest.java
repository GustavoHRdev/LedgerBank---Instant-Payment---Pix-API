package com.pixbanking.payment.integration;

import com.pixbanking.payment.domain.model.PixTransferRequestedEvent;
import com.pixbanking.payment.infra.messaging.OutboxPublisher;
import com.pixbanking.payment.service.TransferProcessingOrchestrator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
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
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "spring.rabbitmq.listener.simple.auto-startup=false"
)
class LiquidationConcurrencyTest {

    private static final UUID PAYER_A_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID PAYEE_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID PAYER_C_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");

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
    private TransferProcessingOrchestrator orchestrator;

    @MockitoBean
    private OutboxPublisher outboxPublisher;

    private JdbcTemplate jdbc;

    @BeforeEach
    void prepareDatabase() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                TRUNCATE TABLE ledger_reconciliation_divergences, ledger_reconciliation_runs,
                    processed_messages, outbox_events, ledger_entries, transfer_requests, pix_keys, accounts
                CASCADE
                """);

        insertAccount(PAYER_A_ID, "Alice Payer");
        insertAccount(PAYEE_ID, "Bob Payee");
        insertAccount(PAYER_C_ID, "Carol Payer");
        insertPixKey(PAYEE_ID, "bob@example.com");
        insertPixKey(PAYER_A_ID, "alice@example.com");
        seedOpeningBalance(PAYER_A_ID, "1000.0000");
        seedOpeningBalance(PAYER_C_ID, "1000.0000");
    }

    @Test
    void concurrentCreditsToSamePayeeKeepRunningBalanceConsistent() throws Exception {
        UUID firstTransferId = UUID.randomUUID();
        UUID secondTransferId = UUID.randomUUID();
        insertPendingTransfer(firstTransferId, PAYER_A_ID, "bob@example.com", "100.0000");
        insertPendingTransfer(secondTransferId, PAYER_C_ID, "bob@example.com", "100.0000");

        boolean bothTransactionsWaitedForPayeeLock;
        try (Connection blockerConnection = dataSource.getConnection();
             ExecutorService executor = Executors.newFixedThreadPool(2)) {
            blockerConnection.setAutoCommit(false);
            try (PreparedStatement lockPayee = blockerConnection.prepareStatement(
                    "SELECT id FROM accounts WHERE id = ? FOR UPDATE")) {
                lockPayee.setObject(1, PAYEE_ID);
                lockPayee.executeQuery().close();
            }

            Future<?> first = executor.submit(() -> orchestrator.process(
                    "concurrent-credit-1",
                    event(firstTransferId, PAYER_A_ID, "bob@example.com", "100.0000")
            ));
            Future<?> second = executor.submit(() -> orchestrator.process(
                    "concurrent-credit-2",
                    event(secondTransferId, PAYER_C_ID, "bob@example.com", "100.0000")
            ));

            bothTransactionsWaitedForPayeeLock = awaitConcurrentLockWaits(10, TimeUnit.SECONDS);
            blockerConnection.commit();
            first.get(20, TimeUnit.SECONDS);
            second.get(20, TimeUnit.SECONDS);
        }

        assertThat(bothTransactionsWaitedForPayeeLock)
                .as("both liquidations must contend for the payee account lock")
                .isTrue();

        List<BigDecimal> creditRunningBalances = jdbc.queryForList(
                """
                SELECT running_balance
                FROM ledger_entries
                WHERE account_id = ? AND entry_type = 'CREDIT' AND transfer_id IN (?, ?)
                ORDER BY entry_sequence
                """,
                BigDecimal.class,
                PAYEE_ID, firstTransferId, secondTransferId
        );
        assertThat(creditRunningBalances)
                .containsExactly(new BigDecimal("100.0000"), new BigDecimal("200.0000"));
        assertThat(lastRunningBalance(PAYEE_ID)).isEqualByComparingTo("200.0000");
        assertThat(signedBalance(PAYEE_ID)).isEqualByComparingTo("200.0000");
        assertThat(transferStatus(firstTransferId)).isEqualTo("COMPLETED");
        assertThat(transferStatus(secondTransferId)).isEqualTo("COMPLETED");
    }

    @Test
    void duplicateTerminalEventsWithDifferentMessageIdsDoNotRepeatFinancialEffects() {
        UUID completedTransferId = UUID.randomUUID();
        insertPendingTransfer(completedTransferId, PAYER_A_ID, "bob@example.com", "100.0000");
        PixTransferRequestedEvent completedEvent =
                event(completedTransferId, PAYER_A_ID, "bob@example.com", "100.0000");

        orchestrator.process("terminal-completed-1", completedEvent);
        orchestrator.process("terminal-completed-2", completedEvent);

        assertThat(countLedgerEntries(completedTransferId, "DEBIT")).isEqualTo(1);
        assertThat(countLedgerEntries(completedTransferId, "CREDIT")).isEqualTo(1);
        assertThat(countOutboxEvents(completedTransferId, "PIX_TRANSFER_COMPLETED")).isEqualTo(1);
        assertThat(countProcessedMessages("terminal-completed-1")).isEqualTo(1);
        assertThat(countProcessedMessages("terminal-completed-2")).isEqualTo(1);
        assertThat(transferStatus(completedTransferId)).isEqualTo("COMPLETED");

        UUID failedTransferId = UUID.randomUUID();
        insertPendingTransfer(failedTransferId, PAYER_A_ID, "bob@example.com", "99999.0000");
        PixTransferRequestedEvent failedEvent =
                event(failedTransferId, PAYER_A_ID, "bob@example.com", "99999.0000");

        orchestrator.process("terminal-failed-1", failedEvent);
        // Even if funds later become available, a FAILED transfer stays terminal.
        seedOpeningBalance(PAYER_A_ID, "100000.0000");
        orchestrator.process("terminal-failed-2", failedEvent);

        assertThat(countLedgerEntries(failedTransferId, "DEBIT")).isZero();
        assertThat(countLedgerEntries(failedTransferId, "CREDIT")).isZero();
        assertThat(countOutboxEvents(failedTransferId, "PIX_TRANSFER_FAILED")).isEqualTo(1);
        assertThat(transferStatus(failedTransferId)).isEqualTo("FAILED");
    }

    @Test
    void selfTransferLocksAccountOnceAndPreservesBalance() {
        UUID transferId = UUID.randomUUID();
        insertPendingTransfer(transferId, PAYER_A_ID, "alice@example.com", "100.0000");

        orchestrator.process(
                "self-transfer-1",
                event(transferId, PAYER_A_ID, "alice@example.com", "100.0000")
        );

        List<BigDecimal> runningBalances = jdbc.queryForList(
                """
                SELECT running_balance
                FROM ledger_entries
                WHERE transfer_id = ?
                ORDER BY entry_sequence
                """,
                BigDecimal.class,
                transferId
        );
        assertThat(runningBalances)
                .containsExactly(new BigDecimal("900.0000"), new BigDecimal("1000.0000"));
        assertThat(lastRunningBalance(PAYER_A_ID)).isEqualByComparingTo("1000.0000");
        assertThat(signedBalance(PAYER_A_ID)).isEqualByComparingTo("1000.0000");
        assertThat(transferStatus(transferId)).isEqualTo("COMPLETED");
    }

    private PixTransferRequestedEvent event(
            UUID transferId,
            UUID sourceAccountId,
            String destinationPixKey,
            String amount
    ) {
        return new PixTransferRequestedEvent(
                transferId,
                sourceAccountId,
                destinationPixKey,
                amount,
                "BRL",
                "test-" + transferId,
                OffsetDateTime.now()
        );
    }

    private void insertAccount(UUID accountId, String ownerName) {
        jdbc.update(
                "INSERT INTO accounts (id, owner_name, status, currency, created_at) VALUES (?, ?, 'ACTIVE', 'BRL', now())",
                accountId, ownerName
        );
    }

    private void insertPixKey(UUID accountId, String value) {
        jdbc.update(
                "INSERT INTO pix_keys (id, account_id, value, active, created_at) VALUES (?, ?, ?, true, now())",
                UUID.randomUUID(), accountId, value
        );
    }

    private void seedOpeningBalance(UUID accountId, String amount) {
        UUID openingTransferId = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO transfer_requests
                    (id, source_account_id, destination_pix_key, amount, currency, status, idempotency_key, created_at, updated_at)
                VALUES (?, ?, 'opening', ?, 'BRL', 'COMPLETED', ?, now(), now())
                """,
                openingTransferId, accountId, new BigDecimal(amount), "opening-" + openingTransferId
        );
        BigDecimal newBalance = signedBalance(accountId).add(new BigDecimal(amount));
        jdbc.update(
                """
                INSERT INTO ledger_entries
                    (id, account_id, transfer_id, entry_type, amount, running_balance, created_at)
                VALUES (?, ?, ?, 'CREDIT', ?, ?, now())
                """,
                UUID.randomUUID(), accountId, openingTransferId, new BigDecimal(amount), newBalance
        );
    }

    private void insertPendingTransfer(
            UUID transferId,
            UUID sourceAccountId,
            String destinationPixKey,
            String amount
    ) {
        jdbc.update(
                """
                INSERT INTO transfer_requests
                    (id, source_account_id, destination_pix_key, amount, currency, status, idempotency_key, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'BRL', 'PENDING', ?, now(), now())
                """,
                transferId, sourceAccountId, destinationPixKey, new BigDecimal(amount), "test-" + transferId
        );
    }

    private BigDecimal lastRunningBalance(UUID accountId) {
        return jdbc.queryForObject(
                """
                SELECT running_balance
                FROM ledger_entries
                WHERE account_id = ?
                ORDER BY entry_sequence DESC
                LIMIT 1
                """,
                BigDecimal.class,
                accountId
        );
    }

    private BigDecimal signedBalance(UUID accountId) {
        return jdbc.queryForObject(
                """
                SELECT COALESCE(SUM(CASE
                    WHEN entry_type IN ('CREDIT', 'REVERSAL_CREDIT') THEN amount
                    WHEN entry_type IN ('DEBIT', 'REVERSAL_DEBIT') THEN -amount
                END), 0.0000)
                FROM ledger_entries
                WHERE account_id = ?
                """,
                BigDecimal.class,
                accountId
        );
    }

    private int countLedgerEntries(UUID transferId, String entryType) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM ledger_entries WHERE transfer_id = ? AND entry_type = ?",
                Integer.class,
                transferId, entryType
        );
    }

    private int countOutboxEvents(UUID transferId, String eventType) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = ?",
                Integer.class,
                transferId, eventType
        );
    }

    private int countProcessedMessages(String messageId) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM processed_messages WHERE message_id = ?",
                Integer.class,
                messageId
        );
    }

    private String transferStatus(UUID transferId) {
        return jdbc.queryForObject(
                "SELECT status FROM transfer_requests WHERE id = ?",
                String.class,
                transferId
        );
    }

    private boolean awaitConcurrentLockWaits(long timeout, TimeUnit timeUnit) throws InterruptedException {
        long deadline = System.nanoTime() + timeUnit.toNanos(timeout);
        while (System.nanoTime() < deadline) {
            Integer waitingTransactions = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM pg_stat_activity WHERE pid <> pg_backend_pid() AND wait_event_type = 'Lock'",
                    Integer.class
            );
            if (waitingTransactions != null && waitingTransactions >= 2) {
                return true;
            }
            Thread.sleep(50);
        }
        return false;
    }
}
