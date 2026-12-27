package com.bank.account.child;

import com.bank.account.currency.ExchangeRates;
import com.bank.account.Account;
import com.bank.account.AccountRepository;
import com.bank.account.AccountService;
import com.bank.account.CustomerServiceClient;
import com.bank.account.TransferLimits;
import com.bank.account.dto.AccountResponse;
import com.bank.account.dto.TransactionResponse;
import com.bank.common.ConflictException;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import com.bank.common.security.Callers;
import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Children's accounts. Staff link a child to their parent (or guardian), both already customers. The parent then
 * sees the child's own accounts and their history (only sees: the child's money is moved only by the child), pays
 * them pocket money every week from one of their own accounts, and can set the child a lower daily transfer limit.
 * Children can't have credit cards, loans or overdrafts (see ChildLinks). Each change is an event, in the audit log.
 */
@Service
@Transactional
public class Children {

    /** What the parent set up. Null amount: no pocket money. */
    public record PocketMoney(BigDecimal amount, DayOfWeek day, Long fromAccountId, Long toAccountId,
            LocalDate nextOn, String problem) {
    }

    public record Child(Long customerId, String name, List<AccountResponse> accounts, PocketMoney pocketMoney,
            TransferLimits.Limits transferLimit) {
    }

    /** A customer's family as the app shows it: their parent if they are a child, and their children. */
    public record Family(Long parentCustomerId, String parentName, List<Child> children) {
    }

    private final JdbcTemplate jdbc;
    private final ChildLinks links;
    private final AccountRepository accounts;
    private final AccountService accountService;
    private final TransferLimits transferLimits;
    private final CustomerServiceClient customerService;
    private final DomainEvents events;
    private final BigDecimal maxPocketMoney;
    private final Clock clock;

    Children(JdbcTemplate jdbc, ChildLinks links, AccountRepository accounts, AccountService accountService,
            TransferLimits transferLimits, CustomerServiceClient customerService, DomainEvents events,
            @Value("${bank.children.max-pocket-money}") BigDecimal maxPocketMoney,
            @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.jdbc = jdbc;
        this.links = links;
        this.accounts = accounts;
        this.accountService = accountService;
        this.transferLimits = transferLimits;
        this.customerService = customerService;
        this.events = events;
        this.maxPocketMoney = maxPocketMoney;
        this.clock = Clock.system(timeZone);
    }

    /** A customer's own family; staff say whose. */
    @Transactional(readOnly = true)
    public Family family(Long customerId) {
        Long parent = links.parentOf(customerId).orElse(null);
        return new Family(parent, parent == null ? null : customerService.nameOf(parent).orElse(null),
                links.childrenOf(customerId).stream().map(this::child).toList());
    }

    /**
     * Staff only. A child has one parent here and can't have children of their own; a parent can't be someone's
     * child. A child can't keep a credit card, loan or overdraft, so those must be closed first.
     */
    public Child link(Long childId, Long parentId) {
        if (childId.equals(parentId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A customer can't be their own parent.");
        }
        customerService.requireExists(childId);
        customerService.requireExists(parentId);
        if (links.isChild(childId)) {
            throw new ConflictException("Customer " + childId + " already has a parent here. Unlink them first.");
        }
        if (links.isParent(childId)) {
            throw new ConflictException("Customer " + childId + " is a parent here, so can't be a child.");
        }
        if (links.isChild(parentId)) {
            throw new ConflictException("Customer " + parentId + " is a child here, so can't be a parent.");
        }
        refuseIfHas(childId, "select count(*) from cards where customer_id = ? and status <> 'CLOSED'", "a credit card");
        refuseIfHas(childId, "select count(*) from loans where customer_id = ? and status in ('REQUESTED', 'ACTIVE')",
                "a loan or loan request");
        refuseIfHas(childId, "select count(*) from accounts where customer_id = ? and overdraft_limit > 0", "an overdraft");
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("""
                insert into children (child_customer_id, parent_customer_id, created_at, updated_at) values (?, ?, ?, ?)
                """, childId, parentId, now, now);
        events.record("CHILD_LINKED", childId, Map.of("customerId", childId, "parentCustomerId", parentId));
        return child(childId);
    }

    /** Staff only, for example when the child grows up. Pocket money stops and the parent's limit goes. */
    public void unlink(Long childId) {
        Long parent = links.parentOf(childId)
                .orElseThrow(() -> new ResourceNotFoundException("Customer " + childId + " has no parent here."));
        transferLimits.removeByParent(childId);
        jdbc.update("delete from children where child_customer_id = ?", childId);
        events.record("CHILD_UNLINKED", childId, Map.of("customerId", childId, "parentCustomerId", parent));
    }

    /** A child's account history, for their parent or staff. Only accounts the child owns. */
    @Transactional(readOnly = true)
    public Page<TransactionResponse> transactions(Authentication caller, Long childId, Long accountId, Pageable pageable) {
        requireMayView(caller, childId);
        if (!accounts.existsByIdAndCustomerId(accountId, childId)) {
            throw new ResourceNotFoundException("Account " + accountId + " not found.");
        }
        return accountService.listTransactions(accountId, pageable);
    }

    /** The parent pays the child every week, on that day, from one of their accounts into one of the child's. */
    public Child setPocketMoney(Authentication caller, Long childId, BigDecimal amount, DayOfWeek day,
            Long fromAccountId, Long toAccountId) {
        Long parent = requireParent(caller, childId);
        if (amount.compareTo(maxPocketMoney) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Pocket money can be at most " + maxPocketMoney.toPlainString() + " a week.");
        }
        if (!accounts.isHeldBy(fromAccountId, parent)) {
            throw new ResourceNotFoundException("Account " + fromAccountId + " not found.");
        }
        if (!accounts.existsByIdAndCustomerId(toAccountId, childId)) {
            throw new ResourceNotFoundException("Account " + toAccountId + " not found.");
        }
        accounts.findById(fromAccountId).ifPresent(account -> ExchangeRates.requireHome(account.getCurrency(), "pocket money"));
        accounts.findById(toAccountId).ifPresent(account -> ExchangeRates.requireHome(account.getCurrency(), "pocket money"));
        LocalDate first = LocalDate.now(clock).with(TemporalAdjusters.nextOrSame(day));
        jdbc.update("""
                update children set pocket_money_amount = ?, pocket_money_day = ?, pocket_money_from_account_id = ?,
                    pocket_money_to_account_id = ?, pocket_money_next_on = ?, pocket_money_problem = null, updated_at = ?
                where child_customer_id = ?""", amount, day.getValue(), fromAccountId, toAccountId,
                Date.valueOf(first), Timestamp.from(clock.instant()), childId);
        events.record("POCKET_MONEY_SET", childId, Map.of("customerId", childId, "parentCustomerId", parent,
                "amount", amount, "day", day.name()));
        return child(childId);
    }

    public Child stopPocketMoney(Authentication caller, Long childId) {
        Long parent = requireParent(caller, childId);
        jdbc.update("""
                update children set pocket_money_amount = null, pocket_money_day = null, pocket_money_from_account_id = null,
                    pocket_money_to_account_id = null, pocket_money_next_on = null, pocket_money_problem = null,
                    updated_at = ?
                where child_customer_id = ?""", Timestamp.from(clock.instant()), childId);
        events.record("POCKET_MONEY_STOPPED", childId, Map.of("customerId", childId, "parentCustomerId", parent));
        return child(childId);
    }

    public Child setLimit(Authentication caller, Long childId, BigDecimal limit) {
        requireParent(caller, childId);
        transferLimits.setByParent(childId, limit);
        return child(childId);
    }

    public Child removeLimit(Authentication caller, Long childId) {
        requireParent(caller, childId);
        transferLimits.removeByParent(childId);
        return child(childId);
    }

    /** Children whose pocket money is due today or was due while the service was down. */
    @Transactional(readOnly = true)
    public List<Long> pocketMoneyDue() {
        return jdbc.queryForList("""
                select child_customer_id from children
                where pocket_money_amount is not null and pocket_money_next_on <= ? order by child_customer_id""",
                Long.class, Date.valueOf(LocalDate.now(clock)));
    }

    /**
     * Pays one child's pocket money if it is due. Its row is locked, so it is paid once. Weeks missed while the
     * service was down are not paid twice: it moves on to the next one. When the parent's account hasn't enough,
     * nothing is paid that week, and the parent is told.
     */
    public boolean payPocketMoneyIfDue(Long childId) {
        LocalDate today = LocalDate.now(clock);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select parent_customer_id, pocket_money_amount, pocket_money_from_account_id, pocket_money_to_account_id,
                       pocket_money_next_on
                from children where child_customer_id = ? and pocket_money_amount is not null for update""", childId);
        if (rows.isEmpty()) {
            return false;
        }
        Map<String, Object> row = rows.get(0);
        LocalDate dueOn = ((Date) row.get("pocket_money_next_on")).toLocalDate();
        if (dueOn.isAfter(today)) {
            return false;
        }
        LocalDate next = dueOn.plusWeeks(1);
        while (!next.isAfter(today)) {
            next = next.plusWeeks(1);
        }
        Long parent = ((Number) row.get("parent_customer_id")).longValue();
        BigDecimal amount = (BigDecimal) row.get("pocket_money_amount");
        Number fromId = (Number) row.get("pocket_money_from_account_id");
        Number toId = (Number) row.get("pocket_money_to_account_id");
        Account from = fromId == null ? null : accounts.findById(fromId.longValue()).orElse(null);
        Account to = toId == null ? null : accounts.findById(toId.longValue()).orElse(null);
        String problem = from == null || to == null ? "The account it is paid from or into was closed."
                : from.available().compareTo(amount) < 0
                        ? "Not enough money in the account ending " + ending(from) + " on " + today + "."
                        : from.getDormantSince() != null
                                ? "The account ending " + ending(from) + " is dormant. Ask the bank to reactivate it."
                                : null;
        if (problem == null) {
            accountService.transfer(from.getId(), to.getAccountNumber(), amount);
            events.record("POCKET_MONEY_PAID", childId,
                    Map.of("customerId", childId, "parentCustomerId", parent, "amount", amount));
        } else {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("customerId", parent);
            data.put("childCustomerId", childId);
            data.put("amount", amount);
            data.put("problem", problem);
            events.record("POCKET_MONEY_MISSED", childId, data);
        }
        jdbc.update("""
                update children set pocket_money_next_on = ?, pocket_money_problem = ?, updated_at = ?
                where child_customer_id = ?""", Date.valueOf(next), problem, Timestamp.from(clock.instant()), childId);
        return problem == null;
    }

    private Child child(Long childId) {
        Map<String, Object> row = jdbc.queryForMap("""
                select pocket_money_amount, pocket_money_day, pocket_money_from_account_id, pocket_money_to_account_id,
                       pocket_money_next_on, pocket_money_problem
                from children where child_customer_id = ?""", childId);
        PocketMoney pocketMoney = row.get("pocket_money_amount") == null ? null : new PocketMoney(
                (BigDecimal) row.get("pocket_money_amount"),
                DayOfWeek.of(((Number) row.get("pocket_money_day")).intValue()),
                row.get("pocket_money_from_account_id") == null ? null
                        : ((Number) row.get("pocket_money_from_account_id")).longValue(),
                row.get("pocket_money_to_account_id") == null ? null
                        : ((Number) row.get("pocket_money_to_account_id")).longValue(),
                ((Date) row.get("pocket_money_next_on")).toLocalDate(),
                (String) row.get("pocket_money_problem"));
        List<AccountResponse> own = accounts.findByCustomerId(childId, Pageable.unpaged()).stream()
                .map(AccountResponse::from).toList();
        return new Child(childId, customerService.nameOf(childId).orElse(null), own, pocketMoney,
                transferLimits.limits(childId));
    }

    /** The caller is this child's parent. Anyone else gets a 404, so ids reveal nothing. */
    private Long requireParent(Authentication caller, Long childId) {
        Long me = Callers.customerIdOf(caller);
        Long parent = links.parentOf(childId).orElse(null);
        if (me == null || !me.equals(parent)) {
            throw new ResourceNotFoundException("Customer " + childId + " not found.");
        }
        return parent;
    }

    private void requireMayView(Authentication caller, Long childId) {
        if (!Callers.isStaff(caller)) {
            requireParent(caller, childId);
        }
    }

    private void refuseIfHas(Long customerId, String countSql, String what) {
        Long count = jdbc.queryForObject(countSql, Long.class, customerId);
        if (count != null && count > 0) {
            throw new ConflictException("A child can't have " + what + ". Close it first, then link them.");
        }
    }

    private static String ending(Account account) {
        String number = account.getAccountNumber();
        return number.substring(number.length() - 4);
    }
}
