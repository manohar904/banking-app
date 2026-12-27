package com.bank.auth;

import com.bank.common.ConflictException;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import com.bank.common.security.Callers;
import com.bank.common.security.StaffRole;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Managers add colleagues and choose what they may do. While there is only one manager, they add people alone, since
 * nobody else could approve. After that a new member of staff is pending until a manager other than whoever added them
 * approves: one person can't make themselves a colleague to approve their own requests. Every step is an event in the
 * audit log, and every member of staff is emailed about each one.
 */
@Service
@Transactional
@RequiredArgsConstructor
public class StaffMembers {

    public record StaffMember(Long id, String email, boolean pending, Long addedByUserId, Long approvedByUserId,
            Instant createdAt, StaffRole role) {

        static StaffMember from(AppUser user) {
            return new StaffMember(user.getId(), user.getEmail(), user.isPending(), user.getAddedByUserId(),
                    user.getApprovedByUserId(), user.getCreatedAt(), user.getStaffRole());
        }
    }

    private final AppUserRepository users;
    private final LoginService logins;
    private final DomainEvents events;
    private final StaffMailer mailer;

    @Transactional(readOnly = true)
    public List<StaffMember> list() {
        return users.findByRoleOrderByCreatedAt(Role.STAFF).stream().map(StaffMember::from).toList();
    }

    public StaffMember add(Authentication caller, String email, String password, StaffRole role) {
        Long me = userIdOf(caller);
        String address = email.strip().toLowerCase(Locale.ROOT);
        if (users.findByEmail(address).isPresent()) {
            throw new ConflictException("Someone already signs in with " + address + ".");
        }
        boolean pending = users.countByStaffRoleAndPendingFalse(StaffRole.MANAGER) > 1;
        AppUser added = users.saveAndFlush(AppUser.staffAddedBy(address, logins.encode(password), me, pending,
                role));
        events.record(pending ? "STAFF_ADDED_PENDING" : "STAFF_ADDED", added.getId(),
                Map.of("addedByUserId", me, "role", role.name()));
        mailer.tellStaff(otherStaff(added.getId()), pending
                ? "A new member of staff is waiting for approval"
                : "A new member of staff was added",
                (pending
                        ? "%s was added as %s and can sign in once another manager approves"
                                + " them, under Staff in the app."
                        : "%s was added as %s and can sign in now.").formatted(address, named(role))
                        + "\nIf this is unexpected, tell the bank's security contact at once.\n");
        return StaffMember.from(added);
    }

    /** Any manager but whoever added them. */
    public StaffMember approve(Authentication caller, Long id) {
        Long me = userIdOf(caller);
        AppUser user = pendingStaff(id);
        if (me.equals(user.getAddedByUserId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "You added this member of staff, so another manager must approve them.");
        }
        user.approve(me);
        events.record("STAFF_APPROVED", id, Map.of("addedByUserId", user.getAddedByUserId(), "approvedByUserId", me));
        mailer.tellStaff(otherStaff(null), "A new member of staff was approved",
                "%s was approved as a member of staff and can sign in now.\n".formatted(user.getEmail()));
        return StaffMember.from(user);
    }

    /** Turns down a member of staff still waiting; the one who added them may take it back too. */
    public void reject(Authentication caller, Long id) {
        Long me = userIdOf(caller);
        AppUser user = pendingStaff(id);
        users.delete(user);
        events.record("STAFF_REJECTED", id, Map.of("addedByUserId", user.getAddedByUserId(), "rejectedByUserId", me));
    }

    /**
     * Changes what a colleague may do. Two managers must be left: otherwise the one remaining could add people
     * alone again, and with them approve their own requests.
     */
    public StaffMember changeRole(Authentication caller, Long id, StaffRole role) {
        Long me = userIdOf(caller);
        List<Long> managers = users.findByStaffRoleAndPendingFalseOrderById(StaffRole.MANAGER).stream()
                .map(AppUser::getId).toList();
        if (!managers.contains(me)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only a manager can change what staff may do.");
        }
        if (me.equals(id)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Another manager must change your role.");
        }
        AppUser user = users.findById(id).filter(found -> found.getRole() == Role.STAFF)
                .orElseThrow(() -> new ResourceNotFoundException("Member of staff " + id + " not found."));
        if (user.isPending()) {
            throw new ConflictException("This member of staff is still waiting for approval.");
        }
        StaffRole before = user.getStaffRole();
        if (before == role) {
            return StaffMember.from(user);
        }
        if (before == StaffRole.MANAGER && managers.size() <= 2) {
            throw new ConflictException("The bank needs two managers. Make someone else a manager first.");
        }
        user.changeStaffRole(role);
        events.record("STAFF_ROLE_CHANGED", id, Map.of("changedByUserId", me, "role", role.name(),
                "before", before == null ? "NONE" : before.name()));
        mailer.tellStaff(otherStaff(null), "A staff role was changed",
                "%s is now %s.\nIf this is unexpected, tell the bank's security contact at once.\n"
                        .formatted(user.getEmail(), named(role)));
        return StaffMember.from(user);
    }

    private static String named(StaffRole role) {
        return switch (role) {
            case MANAGER -> "a manager";
            case TELLER -> "a teller";
            case AUDITOR -> "an auditor";
        };
    }

    private AppUser pendingStaff(Long id) {
        AppUser user = users.findById(id).filter(found -> found.getRole() == Role.STAFF)
                .orElseThrow(() -> new ResourceNotFoundException("Member of staff " + id + " not found."));
        if (!user.isPending()) {
            throw new ConflictException("This member of staff is not waiting for approval.");
        }
        return user;
    }

    /** The emails of staff who can sign in, but not except. */
    private List<String> otherStaff(Long except) {
        return users.findByRoleOrderByCreatedAt(Role.STAFF).stream()
                .filter(user -> !user.isPending() && !user.getId().equals(except))
                .map(AppUser::getEmail).toList();
    }

    private static Long userIdOf(Authentication caller) {
        return Callers.userIdOf(((JwtAuthenticationToken) caller).getToken());
    }
}
