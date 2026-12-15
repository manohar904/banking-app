package com.bank.account;

import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AccountHolderRepository extends JpaRepository<AccountHolder, AccountHolder.Key> {

    List<AccountHolder> findByAccountIdInOrderByAddedAt(Collection<Long> accountIds);

    List<AccountHolder> findByCustomerId(Long customerId);

    boolean existsByCustomerId(Long customerId);

    long countByAccountId(Long accountId);
}
