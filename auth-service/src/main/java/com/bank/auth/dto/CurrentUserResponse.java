package com.bank.auth.dto;

import com.bank.auth.AppUser;
import com.bank.auth.Role;
import com.bank.common.security.StaffRole;

public record CurrentUserResponse(String email, Role role, Long customerId, Long userId, StaffRole staffRole) {

    public static CurrentUserResponse from(AppUser user) {
        return new CurrentUserResponse(user.getEmail(), user.getRole(), user.getCustomerId(), user.getId(),
                user.getStaffRole());
    }
}
