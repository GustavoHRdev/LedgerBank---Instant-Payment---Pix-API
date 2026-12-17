package com.pixbanking.account.integration;

import com.pixbanking.account.service.ProcessedMessageCleanupService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ProcessedMessageCleanupTest extends BaseIntegrationTest {

    @Autowired
    private ProcessedMessageCleanupService cleanupService;

    @Test
    @DisplayName("limpeza remove apenas processed_messages expiradas")
    void cleanupRemovesOnlyExpiredProcessedMessages() {
        insertProcessedMessage("expired-message", "-1 day");
        insertProcessedMessage("recent-message", "+30 days");

        int deleted = cleanupService.cleanupExpiredMessages();

        assertThat(deleted).isEqualTo(1);
        assertThat(accountJdbc.queryForObject(
                "SELECT COUNT(*) FROM processed_messages WHERE message_id = ?",
                Integer.class,
                "expired-message"
        )).isZero();
        assertThat(accountJdbc.queryForObject(
                "SELECT COUNT(*) FROM processed_messages WHERE message_id = ?",
                Integer.class,
                "recent-message"
        )).isEqualTo(1);
    }

    private void insertProcessedMessage(String messageId, String expiresIn) {
        accountJdbc.update(
                """
                INSERT INTO processed_messages (id, message_id, consumer_name, processed_at, expires_at)
                VALUES (?, ?, 'test-consumer', now(), now() + CAST(? AS interval))
                """,
                UUID.randomUUID(),
                messageId,
                expiresIn
        );
    }
}
