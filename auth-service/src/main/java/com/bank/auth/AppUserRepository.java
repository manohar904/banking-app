package com.bank.auth;

import com.bank.common.security.StaffRole;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

public interface AppUserRepository extends JpaRepository<AppUser, Long> {

    Optional<AppUser> findByEmail(String email);

    Optional<AppUser> findByCustomerId(Long customerId);

    boolean existsByRole(Role role);

    long countByStaffRoleAndPendingFalse(StaffRole staffRole);

    /** Locked, so two changes of role are made one after the other. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    java.util.List<AppUser> findByStaffRoleAndPendingFalseOrderById(StaffRole staffRole);

    java.util.List<AppUser> findByRoleOrderByCreatedAt(Role role);
}
