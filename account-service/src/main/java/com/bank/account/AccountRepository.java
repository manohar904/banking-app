package com.bank.account;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface AccountRepository extends JpaRepository<Account, Long> {

    Page<Account> findByCustomerId(Long customerId, Pageable pageable);

    Optional<Account> findByAccountNumber(String accountNumber);

    boolean existsByCustomerId(Long customerId);

    List<Account> findByCustomerIdOrderById(Long customerId);

    boolean existsByIdAndCustomerId(Long id, Long customerId);

    /** The customer's own accounts and the joint accounts they hold with someone else. */
    @Query("""
            select a from Account a
            where a.customerId = :customerId
               or a.id in (select h.accountId from AccountHolder h where h.customerId = :customerId)""")
    Page<Account> findOwnedOrHeld(Long customerId, Pageable pageable);

    /** True when the customer owns the account or holds it jointly. */
    @Query("""
            select count(a) > 0 from Account a
            where a.id = :id and (a.customerId = :customerId
               or exists (select h from AccountHolder h where h.accountId = a.id and h.customerId = :customerId))""")
    boolean isHeldBy(Long id, Long customerId);

    /** Savings accounts with interest due on or before this day, or not given a first date yet. */
    @Query("""
            select a.id from Account a
            where a.type = com.bank.account.AccountType.SAVINGS
              and (a.nextInterestOn is null or a.nextInterestOn <= :day)
            order by a.id""")
    List<Long> findSavingsIdsWithInterestDueBy(LocalDate day);
}
