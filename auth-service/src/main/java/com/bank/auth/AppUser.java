package com.bank.auth;

import com.bank.common.security.StaffRole;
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
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

/** Someone who can sign in. Only the password hash is ever stored. */
@Entity
@Table(name = "users")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED) // required by JPA, not for application code
public class AppUser {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 254)
    private String email;

    @Column(nullable = false, length = 100)
    private String passwordHash;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private Role role;

    @Column(unique = true)
    private Long customerId;

    @CreationTimestamp
    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(nullable = false)
    private Instant updatedAt;

    /** After the password, a code sent to the email must be entered too. */
    @Column(nullable = false)
    private boolean twoStepEnabled;

    /** Staff only: added by a colleague and waiting for someone else to approve. Can't sign in until then. */
    @Column(nullable = false)
    private boolean pending;

    /** Staff only: who added them in the app, and who approved them. Null for the first member of staff. */
    @Column(updatable = false)
    private Long addedByUserId;

    private Long approvedByUserId;

    /** What a member of staff may do. Null for customers. */
    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    private StaffRole staffRole;

    private AppUser(String email, String passwordHash, Role role, Long customerId) {
        this.email = email;
        this.passwordHash = passwordHash;
        this.role = role;
        this.customerId = customerId;
    }

    /** The first member of staff, a manager. */
    public static AppUser staff(String email, String passwordHash) {
        AppUser user = new AppUser(email, passwordHash, Role.STAFF, null);
        user.staffRole = StaffRole.MANAGER;
        return user;
    }

    /** A member of staff added in the app by another. pending: they wait for a second member of staff to approve. */
    public static AppUser staffAddedBy(String email, String passwordHash, Long addedBy, boolean pending,
            StaffRole staffRole) {
        AppUser user = new AppUser(email, passwordHash, Role.STAFF, null);
        user.addedByUserId = addedBy;
        user.pending = pending;
        user.staffRole = staffRole;
        return user;
    }

    public void changeStaffRole(StaffRole staffRole) {
        this.staffRole = staffRole;
    }

    public void approve(Long by) {
        this.pending = false;
        this.approvedByUserId = by;
    }

    public static AppUser customer(Long customerId, String email, String passwordHash) {
        return new AppUser(email, passwordHash, Role.CUSTOMER, customerId);
    }

    /** Codes would go to the new address, which nobody has shown arrives yet, so two-step is turned off. */
    public void changeEmail(String email) {
        if (!email.equals(this.email)) {
            this.twoStepEnabled = false;
        }
        this.email = email;
    }

    public void changePasswordHash(String passwordHash) {
        this.passwordHash = passwordHash;
    }

    public void turnOnTwoStep() {
        this.twoStepEnabled = true;
    }

    public void turnOffTwoStep() {
        this.twoStepEnabled = false;
    }
}
