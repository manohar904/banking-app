package com.bank.auth.dto;

import com.bank.auth.AppUser;
import com.bank.auth.BankUserDetails;
import com.bank.common.security.StaffRole;

/** What the gateway keeps in the session. Never includes the password hash. staffRole is null for customers. */
public record VerifiedUserResponse(long userId, String email, String role, Long customerId, StaffRole staffRole) {

    public static VerifiedUserResponse from(BankUserDetails user) {
        String role = user.getAuthorities().iterator().next().getAuthority().substring("ROLE_".length());
        return new VerifiedUserResponse(user.getUserId(), user.getUsername(), role, user.getCustomerId(),
                user.getStaffRole());
    }

    public static VerifiedUserResponse of(AppUser user) {
        return new VerifiedUserResponse(user.getId(), user.getEmail(), user.getRole().name(), user.getCustomerId(),
                user.getStaffRole());
    }
}
