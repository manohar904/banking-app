package com.bank.account.child;

import com.bank.common.ConflictException;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Who is whose child. Only lookups, so the services that refuse children something (cards, loans, overdrafts) and
 * deleting a customer can ask without depending on the rest of Children.
 */
@Component
@RequiredArgsConstructor
public class ChildLinks {

    private final JdbcTemplate jdbc;

    public Optional<Long> parentOf(Long customerId) {
        List<Long> parents = jdbc.queryForList(
                "select parent_customer_id from children where child_customer_id = ?", Long.class, customerId);
        return parents.stream().findFirst();
    }

    public boolean isChild(Long customerId) {
        return parentOf(customerId).isPresent();
    }

    public boolean isParent(Long customerId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists (select 1 from children where parent_customer_id = ?)", Boolean.class, customerId));
    }

    public List<Long> childrenOf(Long parentCustomerId) {
        return jdbc.queryForList("select child_customer_id from children where parent_customer_id = ? order by created_at",
                Long.class, parentCustomerId);
    }

    /** what: "a credit card", "a loan", "an overdraft". */
    public void refuseIfChild(Long customerId, String what) {
        if (isChild(customerId)) {
            throw new ConflictException("Children can't have " + what + ".");
        }
    }

    /** Part of deleting a customer: unlink them from their parent or children first. */
    public void refuseIfLinked(Long customerId) {
        if (isChild(customerId) || isParent(customerId)) {
            throw new ConflictException("Customer " + customerId
                    + " is linked to a parent or child. Unlink them first, on the customer's page.");
        }
    }
}
