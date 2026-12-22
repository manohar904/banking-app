package com.bank.customer.help;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "help_requests")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED) // required by JPA, not for application code
public class HelpRequest {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, updatable = false)
    private Long customerId;

    @Column(nullable = false, length = 120, updatable = false)
    private String subject;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private HelpStatus status;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    /** When the last message was sent or the request was closed. Lists are sorted by it. */
    @Column(nullable = false)
    private Instant updatedAt;

    /** True when staff started the conversation, rather than the customer asking. */
    @Column(nullable = false, updatable = false)
    private boolean openedByBank;

    /** When each side last wrote, and last read the conversation. The bank's side is shared by all staff. */
    private Instant customerLastMessageAt;
    private Instant bankLastMessageAt;
    private Instant customerReadAt;
    private Instant bankReadAt;

    /** Its first message is added with messageSent. */
    HelpRequest(Long customerId, String subject, boolean openedByBank, Instant now) {
        this.customerId = customerId;
        this.subject = subject;
        this.openedByBank = openedByBank;
        this.status = openedByBank ? HelpStatus.ANSWERED : HelpStatus.WAITING_FOR_BANK;
        this.createdAt = now;
        this.updatedAt = now;
    }

    /** Whoever writes has read everything before it. */
    void messageSent(boolean fromBank, Instant now) {
        this.status = fromBank ? HelpStatus.ANSWERED : HelpStatus.WAITING_FOR_BANK;
        this.updatedAt = now;
        if (fromBank) {
            this.bankLastMessageAt = now;
        } else {
            this.customerLastMessageAt = now;
        }
        readBy(fromBank, now);
    }

    void readBy(boolean bank, Instant now) {
        if (bank) {
            this.bankReadAt = now;
        } else {
            this.customerReadAt = now;
        }
    }

    /** Whether the other side wrote something this side hasn't read yet. */
    public boolean unreadFor(boolean bank) {
        Instant written = bank ? customerLastMessageAt : bankLastMessageAt;
        Instant read = bank ? bankReadAt : customerReadAt;
        return written != null && (read == null || written.isAfter(read));
    }

    void close(boolean byBank, Instant now) {
        this.status = HelpStatus.CLOSED;
        this.updatedAt = now;
        readBy(byBank, now);
    }
}
