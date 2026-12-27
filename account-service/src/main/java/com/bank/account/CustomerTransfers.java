package com.bank.account;

import com.bank.account.currency.ExchangeRates;
import com.bank.account.dto.AccountResponse;
import com.bank.account.dto.TransferAllowanceResponse;
import com.bank.account.dto.TransferRequest;
import com.bank.account.flag.PaymentFlags;
import com.bank.common.ResourceNotFoundException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Transfers a customer sends themselves. Each customer may send up to a daily limit, counted over
 * all their accounts, from midnight in the configured time zone. Staff transfers have no limit and
 * do not count towards it.
 */
@Service
@Transactional
public class CustomerTransfers {

    private final AccountService accountService;
    /** The same per-customer lock that opening an account takes; sharing it is harmless. */
    private final RetiredCustomers customerLock;
    private final JdbcTemplate jdbc;
    private final AccountRepository accountRepository;
    /** Unusual transfers are flagged for staff; nothing is stopped. */
    private final PaymentFlags paymentFlags;
    /** Large transfers need an emailed code. */
    private final TransferConfirmations confirmations;
    /** New payees can only be sent a little at first. */
    private final NewPayeeCoolingOff coolingOff;
    /** Each customer's daily limit: the bank's, unless staff or the customer changed it. */
    private final TransferLimits limits;
    /** Limits and thresholds are in rupees, so an amount from a foreign currency account counts at its value in rupees. */
    private final ExchangeRates rates;
    private final Clock clock;

    CustomerTransfers(AccountService accountService, RetiredCustomers customerLock, JdbcTemplate jdbc,
            AccountRepository accountRepository, PaymentFlags paymentFlags, TransferConfirmations confirmations,
            NewPayeeCoolingOff coolingOff, TransferLimits limits, ExchangeRates rates,
            @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.accountService = accountService;
        this.accountRepository = accountRepository;
        this.paymentFlags = paymentFlags;
        this.confirmations = confirmations;
        this.coolingOff = coolingOff;
        this.customerLock = customerLock;
        this.jdbc = jdbc;
        this.limits = limits;
        this.rates = rates;
        this.clock = Clock.system(timeZone);
    }

    /**
     * The customer's lock is held until the transfer commits, so two transfers sent at the same
     * moment are counted one after the other and cannot both slip under the limit. The caller has
     * already checked that the account is the customer's.
     */
    public AccountResponse transfer(Long customerId, Long fromAccountId, String toAccountNumber, BigDecimal amount) {
        BigDecimal inInr = requireWithinToday(customerId, fromAccountId, amount);
        AccountResponse sent = accountService.transfer(fromAccountId, toAccountNumber, amount, customerId);
        paymentFlags.transferSent(customerId, accountRepository.findById(fromAccountId).orElseThrow(), toAccountNumber, inInr);
        return sent;
    }

    /**
     * Refuses an amount that would take the customer over today's limit. Their lock is held until the caller's
     * transaction commits. Also for bill payments, which share the limit. Returns the amount's value in rupees.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public BigDecimal requireWithinToday(Long customerId, Long fromAccountId, BigDecimal amount) {
        customerLock.lock(customerId);
        BigDecimal inInr = inInr(fromAccountId, amount);
        BigDecimal dailyLimit = limits.today(customerId);
        BigDecimal remaining = dailyLimit.subtract(sentToday(customerId)).max(BigDecimal.ZERO);
        if (inInr.compareTo(remaining) > 0) {
            throw new TransferLimitExceededException(remaining.signum() == 0
                    ? "You have reached today's transfer limit of " + dailyLimit.toPlainString() + " INR"
                            + ". You can send more tomorrow."
                    : "This is more than you can send today. Your daily limit is " + dailyLimit.toPlainString() + " INR"
                            + ", and you can still send " + remaining.toPlainString() + " INR today.");
        }
        return inInr;
    }

    /**
     * A transfer the customer sends from the app. A large one to someone else needs the code emailed to them:
     * without it, nothing is sent and the answer says a code is on its way (428). The limit, the balance and the
     * destination are checked first, so a code is only sent for a transfer that could go through.
     */
    @Transactional(noRollbackFor = {TransferCodeRequiredException.class, WrongTransferCodeException.class})
    public AccountResponse sendFromApp(Long customerId, Long fromAccountId, TransferRequest request) {
        BigDecimal inInr = inInr(fromAccountId, request.amount());
        coolingOff.check(customerId, request.toAccountNumber(), inInr);
        if (confirmations.needed(customerId, request.toAccountNumber(), inInr)) {
            if (request.confirmationId() == null || request.code() == null) {
                checkBeforeSendingACode(customerId, fromAccountId, request);
                throw confirmations.start(customerId, fromAccountId, request.toAccountNumber(), request.amount());
            }
            confirmations.use(customerId, fromAccountId, request.toAccountNumber(), request.amount(),
                    request.confirmationId(), request.code());
        }
        return transfer(customerId, fromAccountId, request.toAccountNumber(), request.amount());
    }

    private void checkBeforeSendingACode(Long customerId, Long fromAccountId, TransferRequest request) {
        BigDecimal dailyLimit = limits.today(customerId);
        BigDecimal remaining = dailyLimit.subtract(sentToday(customerId)).max(BigDecimal.ZERO);
        if (inInr(fromAccountId, request.amount()).compareTo(remaining) > 0) {
            throw new TransferLimitExceededException("This is more than you can send today. Your daily limit is "
                    + dailyLimit.toPlainString() + " INR, and you can still send " + remaining.toPlainString() + " INR today.");
        }
        Account from = accountRepository.findById(fromAccountId)
                .orElseThrow(() -> new ResourceNotFoundException("Account " + fromAccountId + " not found."));
        from.requireNotDormant();
        if (from.available().compareTo(request.amount()) < 0) {
            from.withdraw(request.amount()); // throws, with the usual message; nothing is saved
        }
        Account to = accountRepository.findByAccountNumber(request.toAccountNumber())
                .orElseThrow(() -> new ResourceNotFoundException(
                        "No account has the number " + request.toAccountNumber() + "."));
        if (to.getId().equals(fromAccountId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "An account cannot transfer to itself.");
        }
    }

    /**
     * How much may still be sent today. customerId is whose limit: the signed-in customer, who on a joint
     * account may not be the owner, or null for the account's owner (when staff ask).
     */
    @Transactional(readOnly = true)
    public TransferAllowanceResponse allowance(Long accountId, Long customerId) {
        Long whose = customerId != null ? customerId : accountService.get(accountId).customerId();
        BigDecimal sent = sentToday(whose);
        BigDecimal dailyLimit = limits.today(whose);
        return new TransferAllowanceResponse(dailyLimit, sent, dailyLimit.subtract(sent).max(BigDecimal.ZERO));
    }

    /** What an amount sent from this account is worth in rupees. */
    private BigDecimal inInr(Long fromAccountId, BigDecimal amount) {
        return accountRepository.findById(fromAccountId).map(from -> rates.toInr(from.getCurrency(), amount)).orElse(amount);
    }

    /**
     * Transfers and bill payments the customer sent themselves today, from their own accounts and joint accounts they hold. Older
     * entries have no sender recorded; they were all sent by the account's owner.
     */
    private BigDecimal sentToday(Long customerId) {
        Instant startOfDay = LocalDate.now(clock).atStartOfDay(clock.getZone()).toInstant();
        return jdbc.queryForObject("""
                select coalesce(sum(t.amount_inr), 0) from account_transactions t
                join accounts a on a.id = t.account_id
                where (a.customer_id = ? or a.id in (select account_id from account_holders where customer_id = ?))
                  and coalesce(t.sent_by_customer_id, a.customer_id) = ?
                  and t.type in ('TRANSFER_OUT', 'BILL_PAYMENT') and t.by_customer and t.created_at >= ?
                """, BigDecimal.class, customerId, customerId, customerId, java.sql.Timestamp.from(startOfDay));
    }
}
