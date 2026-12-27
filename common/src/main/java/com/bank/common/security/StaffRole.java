package com.bank.common.security;

/** What a member of staff may do. All of them may read everything staff can see. */
public enum StaffRole {
    /** Everything. */
    MANAGER,
    /** The daily work with customers, but not decisions such as loans, limits, rates and who works here. */
    TELLER,
    /** Reads everything and changes nothing but their own sign-in. */
    AUDITOR
}
