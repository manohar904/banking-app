package com.bank.gateway;

import java.io.Serializable;

/**
 * The signed-in user held in the session. Carries the ids that access checks need. staffRole is null for customers, and
 * for staff whose session is from before there were staff roles, who can only read until they sign in again.
 */
public record SignedInUser(long userId, String email, String role, Long customerId, String staffRole)
        implements Serializable {
}
