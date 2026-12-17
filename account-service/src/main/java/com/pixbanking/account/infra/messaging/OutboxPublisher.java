package com.pixbanking.account.infra.messaging;

import com.pixbanking.account.domain.model.OutboxEvent;
import com.pixbanking.account.domain.model.OutboxEventStatus;
import com.pixbanking.account.domain.model.OutboxEventType;
import com.pixbanking.account.domain.repository.OutboxEventRepository;
import com.pixbanking.account.infra.config.MessagingProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Component
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private final OutboxEventRepository outboxEventRepository;
    private final RabbitTemplate rabbitTemplate;
    private final MessagingProperties properties;
    private final MeterRegistry meterRegistry;

    public OutboxPublisher(
            OutboxEventRepository outboxEventRepository,
            RabbitTemplate rabbitTemplate,
            MessagingProperties properties,
            MeterRegistry meterRegistry
    ) {
        this.outboxEventRepository = outboxEventRepository;
        this.rabbitTemplate = rabbitTemplate;
        this.properties = properties;
        this.meterRegistry = meterRegistry;
    }

    @Scheduled(fixedDelayString = "PT2S")
    @Transactional
    public void publishPendingEvents() {
        List<OutboxEvent> events = outboxEventRepository.findTopByStatusOrderByCreatedAtAsc(
                OutboxEventStatus.PENDING,
                PageRequest.of(0, properties.outboxPublishBatchSize())
        );

        for (OutboxEvent event : events) {
            try {
                rabbitTemplate.convertAndSend(
                        properties.pixRequestedExchange(),
                        routingKeyFor(event),
                        event.getPayload(),
                        message -> {
                            message.getMessageProperties().setMessageId(event.getId().toString());
                            message.getMessageProperties().setContentType("application/json");
                            message.getMessageProperties().setHeader("eventType", event.getEventType());
                            return message;
                        }
                );
                event.markPublished();
                meterRegistry.counter("ledgerbank.outbox.events", "outcome", "published").increment();
            } catch (IllegalArgumentException ex) {
                // An unsupported event type will never become publishable; do
                // not let it block every later event in the batch forever.
                event.markFailed();
                meterRegistry.counter("ledgerbank.outbox.events", "outcome", "unsupported").increment();
                log.error("outbox_event_unsupported eventId={} eventType={}", event.getId(), event.getEventType(), ex);
            } catch (RuntimeException ex) {
                // Keep the event pending so the next scheduler cycle can retry publication.
                meterRegistry.counter("ledgerbank.outbox.events", "outcome", "publish_failed").increment();
                log.warn("outbox_publish_failed eventId={} eventType={}", event.getId(), event.getEventType(), ex);
            }
        }
    }

    private String routingKeyFor(OutboxEvent event) {
        if (OutboxEventType.PIX_TRANSFER_REQUESTED.equals(event.getEventType())) {
            return properties.pixRequestedRoutingKey();
        }
        throw new IllegalArgumentException("Unsupported outbox event type: " + event.getEventType());
    }
}
