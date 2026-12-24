package com.bank.account.card;

import com.bank.account.currency.ExchangeRates;
import com.bank.account.Account;
import com.bank.account.AccountRepository;
import com.bank.account.AccountTransaction;
import com.bank.account.AccountTransactionRepository;
import com.bank.account.TransactionType;
import com.bank.common.ConflictException;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import com.bank.common.security.Callers;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Cashback on card purchases: each one earns a percentage of its amount, dropping part-cents. On the first of
 * each month what was earned in the months before is paid into the account the customer picked, or their oldest
 * checking account (any account, if they have no checking account). With no account at all it waits.
 */
@Service
@Transactional
public class CardCashback {

    public record PayInto(@NotNull Long accountId) {
    }

    /**
     * waiting is earned but not paid yet; paidTotal is everything paid so far. accountNumber is where the next
     * payment goes, null when the customer has no account; chosen says whether they picked it themselves.
     */
    public record View(BigDecimal percent, BigDecimal waiting, BigDecimal paidTotal, LocalDate nextPaymentOn,
            Long accountId, String accountNumber, boolean chosen) {
    }

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final JdbcTemplate jdbc;
    private final CardRepository cards;
    private final AccountRepository accounts;
    private final AccountTransactionRepository ledger;
    private final DomainEvents events;
    private final BigDecimal percent;
    private final Clock clock;

    CardCashback(JdbcTemplate jdbc, CardRepository cards, AccountRepository accounts,
            AccountTransactionRepository ledger, DomainEvents events,
            @Value("${bank.cards.cashback.percent}") BigDecimal percent,
            @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.jdbc = jdbc;
        this.cards = cards;
        this.accounts = accounts;
        this.ledger = ledger;
        this.events = events;
        this.percent = percent;
        this.clock = Clock.system(timeZone);
    }

    /** Call after the purchase has been written, in the same database transaction. */
    void purchased(CardTransaction purchase) {
        BigDecimal earned = earnedOn(purchase.getAmount(), percent);
        if (earned.signum() <= 0) {
            return;
        }
        jdbc.update("""
                insert into card_cashback (card_id, card_transaction_id, amount, earned_at) values (?, ?, ?, ?)
                """, purchase.getCardId(), purchase.getId(), earned, Timestamp.from(purchase.getCreatedAt()));
    }

    /** A refunded purchase earns nothing, unless its cashback was already paid: that is kept. */
    void refunded(Long purchaseId) {
        jdbc.update("delete from card_cashback where card_transaction_id = ? and payout_id is null", purchaseId);
    }

    static BigDecimal earnedOn(BigDecimal amount, BigDecimal percent) {
        return amount.multiply(percent).divide(HUNDRED, 2, RoundingMode.DOWN);
    }

    /** A customer sees their own cards'; anyone else's card is a 404, as everywhere for cards. */
    @Transactional(readOnly = true)
    public View view(Authentication caller, Long cardId) {
        return view(cards.findById(cardId).filter(card -> Callers.canViewCustomer(caller, card.getCustomerId()))
                .orElseThrow(() -> notFound(cardId)));
    }

    /** Picks the account it is paid into: one the card's owner owns. */
    public View payInto(Authentication caller, Long cardId, Long accountId) {
        Card card = cards.findForUpdate(cardId)
                .filter(found -> Callers.canViewCustomer(caller, found.getCustomerId()))
                .orElseThrow(() -> notFound(cardId));
        if (card.getStatus() == CardStatus.CLOSED) {
            throw new ConflictException("This card is closed.");
        }
        Account account = accounts.findById(accountId)
                .filter(found -> found.getCustomerId().equals(card.getCustomerId()))
                .orElseThrow(() -> new ResourceNotFoundException("Account " + accountId + " not found."));
        ExchangeRates.requireHome(account.getCurrency(), "cashback");
        jdbc.update("update cards set cashback_account_id = ? where id = ?", account.getId(), cardId);
        events.record("CASHBACK_ACCOUNT_SET", CardService.auditId(card), Map.of("customerId", card.getCustomerId(),
                "accountId", accountId));
        return view(card);
    }

    private View view(Card card) {
        BigDecimal waiting = jdbc.queryForObject(
                "select coalesce(sum(amount), 0) from card_cashback where card_id = ? and payout_id is null",
                BigDecimal.class, card.getId());
        BigDecimal paid = jdbc.queryForObject(
                "select coalesce(sum(amount), 0) from card_cashback_payouts where card_id = ?",
                BigDecimal.class, card.getId());
        Optional<Account> account = accountFor(card.getId(), card.getCustomerId());
        return new View(percent, waiting.setScale(2), paid.setScale(2), YearMonth.now(clock).plusMonths(1).atDay(1),
                account.map(Account::getId).orElse(null), account.map(Account::getAccountNumber).orElse(null),
                chosenAccount(card.getId()) != null);
    }

    /** Cards, closed ones too, with cashback earned before this month that is not paid yet. */
    @Transactional(readOnly = true)
    public List<Long> dueCardIds() {
        return jdbc.queryForList("""
                select card_id from card_cashback where payout_id is null and earned_at < ?
                group by card_id order by card_id
                """, Long.class, startOfThisMonth());
    }

    /**
     * Pays what the card earned before this month, if anything is still waiting. The card's lock keeps two copies
     * of the service from paying the same cashback. Returns whether something was paid.
     */
    public boolean payIfDue(Long cardId) {
        Card card = cards.findForUpdate(cardId).orElse(null);
        if (card == null) {
            return false;
        }
        Timestamp before = startOfThisMonth();
        BigDecimal due = jdbc.queryForObject("""
                select coalesce(sum(amount), 0) from card_cashback
                where card_id = ? and payout_id is null and earned_at < ?
                """, BigDecimal.class, cardId, before);
        if (due.signum() <= 0) {
            return false;
        }
        Account account = accountFor(cardId, card.getCustomerId()).orElse(null);
        if (account == null) {
            return false; // Waits until the customer has an account.
        }
        account.deposit(due);
        Account saved = accounts.saveAndFlush(account);
        ledger.save(new AccountTransaction(saved, TransactionType.CASHBACK, due));
        Long payout = jdbc.queryForObject("""
                insert into card_cashback_payouts (card_id, account_id, amount, paid_at) values (?, ?, ?, ?) returning id
                """, Long.class, cardId, saved.getId(), due, Timestamp.from(clock.instant()));
        jdbc.update("update card_cashback set payout_id = ? where card_id = ? and payout_id is null and earned_at < ?",
                payout, cardId, before);
        String number = saved.getAccountNumber();
        events.record("CASHBACK_PAID", saved.getId(), Map.of("amount", due, "balanceAfter", saved.getBalance(),
                "customerId", saved.getCustomerId(), "accountEnding", number.substring(number.length() - 4),
                "cardId", cardId));
        return true;
    }

    /** Where money the bank owes the card's owner goes: the account they picked, or their oldest. */
    public Optional<Account> accountFor(Long cardId, Long customerId) {
        Long chosen = chosenAccount(cardId);
        if (chosen != null) {
            return accounts.findById(chosen);
        }
        return jdbc.queryForList("""
                select id from accounts where customer_id = ? and currency = 'INR'
                order by (type = 'CHECKING') desc, id limit 1
                """, Long.class, customerId).stream().findFirst().flatMap(accounts::findById);
    }

    private Long chosenAccount(Long cardId) {
        return jdbc.queryForObject("select cashback_account_id from cards where id = ?", Long.class, cardId);
    }

    private Timestamp startOfThisMonth() {
        return Timestamp.from(YearMonth.now(clock).atDay(1).atStartOfDay(clock.getZone()).toInstant());
    }

    private static ResourceNotFoundException notFound(Long id) {
        return new ResourceNotFoundException("Card " + id + " not found.");
    }
}
