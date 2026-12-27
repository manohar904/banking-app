package com.bank.account.bill;

import com.bank.account.Account;
import com.bank.account.AccountRepository;
import com.bank.account.AccountTransaction;
import com.bank.account.AccountTransactionRepository;
import com.bank.account.CustomerTransfers;
import com.bank.account.currency.ExchangeRates;
import com.bank.account.roundup.RoundUps;
import com.bank.account.spending.SpendingAlerts;
import com.bank.common.ConflictException;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Bill payments. Staff keep the list of billers; a customer pays one from an account they hold, with the number on
 * the bill. It is spending, counts towards the customer's daily transfer limit and is rounded up like other
 * payments. The emailed code and the limit for new payees don't apply: only staff decide who can be paid this way.
 * Who may use the account is checked by the caller.
 */
@Service
@Transactional
@RequiredArgsConstructor
public class Bills {

    static final int SHOWN = 20;

    public enum Category { ELECTRICITY, GAS, WATER, PHONE, INTERNET, INSURANCE, SCHOOL, OTHER }

    public record Biller(Long id, String name, Category category, String referenceLabel, boolean active) {
    }

    /** active: null means yes. */
    public record SaveBiller(@NotBlank @Size(max = 60) String name, @NotNull Category category,
            @NotBlank @Size(max = 40) String referenceLabel, Boolean active) {
    }

    public record NewPayment(@NotNull Long accountId, @NotNull Long billerId,
            @NotNull @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9/-]{2,29}",
                    message = "must be 3 to 30 letters and digits, as on the bill") String reference,
            @NotNull @DecimalMin("0.01") @Digits(integer = 17, fraction = 2) BigDecimal amount) {
    }

    public record Payment(Long id, Long billerId, String biller, boolean billerActive, String reference,
            BigDecimal amount, Long accountId, String accountNumber, Instant paidAt) {
    }

    private static final String BILLERS = "select id, name, category, reference_label, active from billers";
    private static final RowMapper<Biller> BILLER = (row, number) -> new Biller(row.getLong(1), row.getString(2),
            Category.valueOf(row.getString(3)), row.getString(4), row.getBoolean(5));
    private static final String PAYMENTS = """
            select p.id, p.biller_id, t.biller_name, b.active, p.reference, p.amount, p.account_id, a.account_number, p.paid_at
            from bill_payments p join billers b on b.id = p.biller_id join accounts a on a.id = p.account_id
            join account_transactions t on t.id = p.transaction_id
            """;
    private static final RowMapper<Payment> PAYMENT = (row, number) -> new Payment(row.getLong(1), row.getLong(2),
            row.getString(3), row.getBoolean(4), row.getString(5), row.getBigDecimal(6), row.getLong(7),
            row.getString(8), row.getTimestamp(9).toInstant());

    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final AccountTransactionRepository ledger;
    private final CustomerTransfers transfers;
    private final SpendingAlerts spendingAlerts;
    private final RoundUps roundUps;
    private final DomainEvents events;
    private final Clock clock = Clock.systemUTC();

    @Transactional(readOnly = true)
    public List<Biller> billers(boolean withInactive) {
        return jdbc.query(BILLERS + (withInactive ? "" : " where active") + " order by category, lower(name)", BILLER);
    }

    public Biller add(SaveBiller request) {
        Timestamp now = Timestamp.from(clock.instant());
        try {
            Long id = jdbc.queryForObject("""
                    insert into billers (name, category, reference_label, active, created_at, updated_at)
                    values (?, ?, ?, ?, ?, ?) returning id""", Long.class, request.name().strip(),
                    request.category().name(), request.referenceLabel().strip(), !Boolean.FALSE.equals(request.active()),
                    now, now);
            events.record("BILLER_ADDED", auditId(id), Map.of("biller", request.name().strip()));
            return biller(id);
        } catch (DuplicateKeyException e) {
            throw new ConflictException("There is already a biller called " + request.name().strip() + ".");
        }
    }

    /** Renames it, or turns it off or on again. */
    public Biller change(Long id, SaveBiller request) {
        boolean active = !Boolean.FALSE.equals(request.active());
        try {
            int changed = jdbc.update("""
                    update billers set name = ?, category = ?, reference_label = ?, active = ?, updated_at = ?
                    where id = ?""", request.name().strip(), request.category().name(),
                    request.referenceLabel().strip(), active, Timestamp.from(clock.instant()), id);
            if (changed == 0) {
                throw new ResourceNotFoundException("Biller " + id + " not found.");
            }
        } catch (DuplicateKeyException e) {
            throw new ConflictException("There is already a biller called " + request.name().strip() + ".");
        }
        events.record("BILLER_CHANGED", auditId(id), Map.of("biller", request.name().strip(), "active", active));
        return biller(id);
    }

    @Transactional(readOnly = true)
    public List<Payment> payments(Long customerId) {
        return jdbc.query(PAYMENTS + " where p.customer_id = ? order by p.id desc limit ?", PAYMENT, customerId, SHOWN);
    }

    public Payment pay(Long customerId, NewPayment request) {
        Biller biller = biller(request.billerId());
        if (!biller.active()) {
            throw new ConflictException(biller.name() + " can't be paid here any more.");
        }
        BigDecimal amount = request.amount().setScale(2, RoundingMode.UNNECESSARY);
        // Holds the customer's lock until this commits, so bills and transfers can't slip under the limit together.
        transfers.requireWithinToday(customerId, request.accountId(), amount);
        Account account = accounts.findById(request.accountId())
                .orElseThrow(() -> new ResourceNotFoundException("Account " + request.accountId() + " not found."));
        ExchangeRates.requireHome(account.getCurrency(), "bill payments");
        account.withdraw(amount);
        Account saved = accounts.saveAndFlush(account);
        AccountTransaction entry = ledger.save(
                AccountTransaction.forBill(saved, amount, biller.name(), customerId));
        Long id = jdbc.queryForObject("""
                insert into bill_payments (customer_id, account_id, biller_id, transaction_id, reference, amount, paid_at)
                values (?, ?, ?, ?, ?, ?, ?) returning id""", Long.class, customerId, saved.getId(), biller.id(),
                entry.getId(), request.reference(), amount, Timestamp.from(clock.instant()));
        String number = saved.getAccountNumber();
        events.record("BILL_PAID", saved.getId(), Map.of("customerId", saved.getCustomerId(), "amount", amount,
                "biller", biller.name(), "balanceAfter", saved.getBalance(),
                "accountEnding", number.substring(number.length() - 4)));
        spendingAlerts.moneyWentOut(saved);
        roundUps.moneyWentOut(saved, amount, null);
        return jdbc.queryForObject(PAYMENTS + " where p.id = ?", PAYMENT, id);
    }

    private Biller biller(Long id) {
        return jdbc.query(BILLERS + " where id = ?", BILLER, id).stream().findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Biller " + id + " not found."));
    }

    /** Biller and account ids can be the same number, so the audit log names these "biller-<id>". */
    private static String auditId(Long id) {
        return "biller-" + id;
    }
}
