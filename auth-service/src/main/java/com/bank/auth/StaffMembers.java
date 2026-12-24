package com.bank.auth;

import com.bank.common.ConflictException;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import com.bank.common.security.Callers;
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
 * Staff add colleagues. While there is only one member of staff, they add the second alone, since nobody else could
 * approve. After that a new member of staff is pending until someone other than whoever added them approves: one
 * person can't make themselves a colleague to approve their own requests. Every step is an event in the audit log,
 * and every member of staff is emailed about each one.
 */
@Service
@Transactional
@RequiredArgsConstructor
public class StaffMembers {

    public record StaffMember(Long id, String email, boolean pending, Long addedByUserId, Long approvedByUserId,
            Instant createdAt) {

        static StaffMember from(AppUser user) {
            return new StaffMember(user.getId(), user.getEmail(), user.isPending(), user.getAddedByUserId(),
                    user.getApprovedByUserId(), user.getCreatedAt());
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

    public StaffMember add(Authentication caller, String email, String password) {
        Long me = userIdOf(caller);
        String address = email.strip().toLowerCase(Locale.ROOT);
        if (users.findByEmail(address).isPresent()) {
            throw new ConflictException("Someone already signs in with " + address + ".");
        }
        boolean pending = users.countByRoleAndPendingFalse(Role.STAFF) > 1;
        AppUser added = users.saveAndFlush(AppUser.staffAddedBy(address, logins.encode(password), me, pending));
        events.record(pending ? "STAFF_ADDED_PENDING" : "STAFF_ADDED", added.getId(), Map.of("addedByUserId", me));
        mailer.tellStaff(otherStaff(added.getId()), pending
                ? "A new member of staff is waiting for approval"
                : "A new member of staff was added",
                (pending
                        ? "%s was added as a member of staff and can sign in once another member of staff approves"
                                + " them, under Staff in the app."
                        : "%s was added as a member of staff and can sign in now.").formatted(address)
                        + "\nIf this is unexpected, tell the bank's security contact at once.\n");
        return StaffMember.from(added);
    }

    /** Anyone on the staff but whoever added them. */
    public StaffMember approve(Authentication caller, Long id) {
        Long me = userIdOf(caller);
        AppUser user = pendingStaff(id);
        if (me.equals(user.getAddedByUserId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "You added this member of staff, so someone else must approve them.");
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
