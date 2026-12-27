package com.bank.account;

import com.bank.account.dto.TransactionResponse;
import jakarta.persistence.EntityManager;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.query.QueryUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Finds an account's entries by kind, day, amount and the other account in a transfer. Every filter is
 * optional and they all have to match. Days are whole days in the bank's time zone, both ends included.
 */
@Service
public class TransactionSearch {

    /** Money coming into the account; everything else is money going out. */
    public static final Set<TransactionType> MONEY_IN = EnumSet.of(TransactionType.DEPOSIT, TransactionType.TRANSFER_IN,
            TransactionType.LOAN_PAYOUT, TransactionType.INTEREST, TransactionType.ROUND_UP_IN,
            TransactionType.CASHBACK, TransactionType.FIXED_DEPOSIT_IN,
            TransactionType.RECURRING_DEPOSIT_IN, TransactionType.SWEEP_IN, TransactionType.REFUND);

    /** Most account numbers one search may look for (a payee name can match several payees). */
    static final int MAX_ACCOUNT_NUMBERS = 20;

    private static final Set<String> SORTABLE = Set.of("id", "createdAt", "amount", "type", "balanceAfter");

    private static final Pattern DIGITS = Pattern.compile("\\d{1,12}");

    public enum Direction { IN, OUT }

    /** What to look for. Nulls and empty lists mean "any". */
    public record Filter(Direction direction, List<TransactionType> types, LocalDate from, LocalDate to,
            BigDecimal minAmount, BigDecimal maxAmount, List<String> accountNumbers) {

        public boolean isEmpty() {
            return direction == null && (types == null || types.isEmpty()) && from == null && to == null
                    && minAmount == null && maxAmount == null && (accountNumbers == null || accountNumbers.isEmpty());
        }
    }

    private final EntityManager entityManager;
    private final Clock clock;

    TransactionSearch(EntityManager entityManager, @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.entityManager = entityManager;
        this.clock = Clock.system(timeZone);
    }

    @Transactional(readOnly = true)
    public Page<TransactionResponse> search(Long accountId, Filter filter, Pageable pageable) {
        check(filter, pageable);
        CriteriaBuilder cb = entityManager.getCriteriaBuilder();

        CriteriaQuery<AccountTransaction> query = cb.createQuery(AccountTransaction.class);
        Root<AccountTransaction> entry = query.from(AccountTransaction.class);
        query.select(entry).where(conditions(cb, entry, accountId, filter))
                .orderBy(QueryUtils.toOrders(pageable.getSort(), entry, cb));
        List<TransactionResponse> content = entityManager.createQuery(query)
                .setFirstResult((int) pageable.getOffset())
                .setMaxResults(pageable.getPageSize())
                .getResultList().stream().map(TransactionResponse::from).toList();

        CriteriaQuery<Long> count = cb.createQuery(Long.class);
        Root<AccountTransaction> counted = count.from(AccountTransaction.class);
        count.select(cb.count(counted)).where(conditions(cb, counted, accountId, filter));
        long total = entityManager.createQuery(count).getSingleResult();

        return new PageImpl<>(content, pageable, total);
    }

    private Predicate[] conditions(CriteriaBuilder cb, Root<AccountTransaction> entry, Long accountId, Filter filter) {
        List<Predicate> all = new ArrayList<>();
        all.add(cb.equal(entry.get("account").get("id"), accountId));
        if (filter.direction() != null) {
            var isIn = entry.get("type").in(MONEY_IN);
            all.add(filter.direction() == Direction.IN ? isIn : cb.not(isIn));
        }
        if (filter.types() != null && !filter.types().isEmpty()) {
            all.add(entry.get("type").in(filter.types()));
        }
        ZoneId zone = clock.getZone();
        if (filter.from() != null) {
            all.add(cb.greaterThanOrEqualTo(entry.get("createdAt"), filter.from().atStartOfDay(zone).toInstant()));
        }
        if (filter.to() != null) {
            all.add(cb.lessThan(entry.get("createdAt"), filter.to().plusDays(1).atStartOfDay(zone).toInstant()));
        }
        if (filter.minAmount() != null) {
            all.add(cb.greaterThanOrEqualTo(entry.get("amount"), filter.minAmount()));
        }
        if (filter.maxAmount() != null) {
            all.add(cb.lessThanOrEqualTo(entry.get("amount"), filter.maxAmount()));
        }
        if (filter.accountNumbers() != null && !filter.accountNumbers().isEmpty()) {
            // Part of a number is enough: people often remember only the last few digits.
            all.add(cb.or(filter.accountNumbers().stream()
                    .map(digits -> cb.like(entry.get("counterpartyAccountNumber"), "%" + digits + "%"))
                    .toArray(Predicate[]::new)));
        }
        return all.toArray(Predicate[]::new);
    }

    private void check(Filter filter, Pageable pageable) {
        pageable.getSort().forEach(order -> {
            if (!SORTABLE.contains(order.getProperty())) {
                throw badRequest("Unknown sort property: " + order.getProperty());
            }
        });
        if (filter.from() != null && filter.to() != null && filter.from().isAfter(filter.to())) {
            throw badRequest("The start date is after the end date.");
        }
        if (filter.from() != null && filter.from().isAfter(LocalDate.now(clock))) {
            throw badRequest("The start date is still to come.");
        }
        if (isNegative(filter.minAmount()) || isNegative(filter.maxAmount())) {
            throw badRequest("Amounts cannot be below zero.");
        }
        if (filter.minAmount() != null && filter.maxAmount() != null
                && filter.minAmount().compareTo(filter.maxAmount()) > 0) {
            throw badRequest("The smallest amount is more than the largest.");
        }
        if (filter.accountNumbers() != null) {
            if (filter.accountNumbers().size() > MAX_ACCOUNT_NUMBERS) {
                throw badRequest("Search for at most " + MAX_ACCOUNT_NUMBERS + " account numbers at once.");
            }
            if (!filter.accountNumbers().stream().allMatch(number -> DIGITS.matcher(number).matches())) {
                throw badRequest("An account number is 1 to 12 digits.");
            }
        }
    }

    private static boolean isNegative(BigDecimal amount) {
        return amount != null && amount.signum() < 0;
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
