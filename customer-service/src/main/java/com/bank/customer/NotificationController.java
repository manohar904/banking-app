package com.bank.customer;

import com.bank.common.security.Callers;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The signed-in customer's own notifications. Customers only (SecurityConfig): staff have none. */
@RestController
@RequestMapping("/api/notifications")
class NotificationController {

    record MarkRead(@NotNull Long upToId) {
    }

    private final Notifications notifications;

    NotificationController(Notifications notifications) {
        this.notifications = notifications;
    }

    @GetMapping
    Notifications.Inbox inbox(Authentication caller) {
        return notifications.inbox(Callers.customerIdOf(caller));
    }

    @PostMapping("/read")
    ResponseEntity<Void> markRead(Authentication caller, @Validated @RequestBody MarkRead request) {
        notifications.markRead(Callers.customerIdOf(caller), request.upToId());
        return ResponseEntity.noContent().build();
    }
}
