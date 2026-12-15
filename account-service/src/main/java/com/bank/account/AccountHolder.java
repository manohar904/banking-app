package com.bank.account;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.io.Serializable;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** Another customer who holds a joint account with its owner. The owner is the account's own customerId. */
@Entity
@Table(name = "account_holders")
@IdClass(AccountHolder.Key.class)
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED) // required by JPA, not for application code
public class AccountHolder {

    /** The two ids together identify a holder. */
    public record Key(Long accountId, Long customerId) implements Serializable {
    }

    @Id
    private Long accountId;

    @Id
    private Long customerId;

    @Column(nullable = false, updatable = false)
    private Instant addedAt;

    AccountHolder(Long accountId, Long customerId, Instant addedAt) {
        this.accountId = accountId;
        this.customerId = customerId;
        this.addedAt = addedAt;
    }
}
