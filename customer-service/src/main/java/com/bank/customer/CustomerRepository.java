package com.bank.customer;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface CustomerRepository extends JpaRepository<Customer, Long> {

    boolean existsByEmail(String email);

    /** Staff finding a customer by email, ignoring case. */
    org.springframework.data.domain.Page<Customer> findByEmailIgnoreCase(String email,
            org.springframework.data.domain.Pageable pageable);

    boolean existsByEmailAndIdNot(String email, Long id);

    /** Locks the row until the transaction ends, for checks that must not run side by side. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from Customer c where c.id = :id")
    Optional<Customer> findForUpdate(Long id);
}
