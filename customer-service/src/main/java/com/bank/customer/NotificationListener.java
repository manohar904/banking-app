package com.bank.customer;

import com.bank.common.events.OutboxRelay;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Its own consumer group, apart from the emails: each keeps its own place in the topic, so a slow mail
 * server never holds up the bell, and the other way round.
 */
@Component
@ConditionalOnProperty(name = "bank.kafka.enabled", matchIfMissing = true)
@RequiredArgsConstructor
class NotificationListener {

    private final Notifications notifications;

    @KafkaListener(topics = OutboxRelay.TOPIC, groupId = "notifications")
    void onEvent(String payload) {
        notifications.handle(payload);
    }
}
