package com.bank.account.card;

import com.bank.account.currency.ExchangeRates;
import com.bank.account.Account;
import com.bank.account.AccountRepository;
import com.bank.account.AccountTransaction;
import com.bank.account.AccountStatements;
import com.bank.account.AccountTransactionRepository;
import com.bank.account.CustomerServiceClient;
import com.bank.account.RetiredCustomers;
import com.bank.account.child.ChildLinks;
import com.bank.account.card.CardDtos.CardResponse;
import com.bank.account.card.CardDtos.CardStatementResponse;
import com.bank.account.card.CardDtos.CardTransactionResponse;
import com.bank.account.roundup.RoundUps;
import com.bank.account.spending.SpendingAlerts;
import com.bank.account.statement.StatementPdf;
import com.bank.account.statement.StatementPdf.Column;
import com.bank.common.ConflictException;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.idempotency.IdempotencyFilter;
import com.bank.common.events.DomainEvents;
import com.bank.common.security.Callers;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Credit cards. Staff issue them, record purchases, change limits and close them; the customer and
 * staff can freeze a card and pay what is owed from one of the customer's accounts. A payment changes
 * the card and the account's balance in one database transaction, so they always agree.
 *
 * <p>A customer only ever sees their own cards: anyone else's answers 404, as if it did not exist.
 */
@Service
@Transactional
public class CardService {

    /** Cards a customer may have open (active or frozen) at once. */
    static final int MAX_OPEN_PER_CUSTOMER = 3;
    /** Cards are valid until the end of the month this many years after they are issued. */
    private static final int YEARS_VALID = 4;

    private final CardRepository cards;
    private final CardTransactionRepository cardLedger;
    private final AccountRepository accounts;
    private final AccountTransactionRepository accountLedger;
    private final CustomerServiceClient customerService;
    /** The per-customer lock that opening an account takes. */
    private final RetiredCustomers retiredCustomers;
    private final DomainEvents events;
    private final SpendingAlerts spendingAlerts;
    private final RoundUps roundUps;
    private final BigDecimal maxLimit;
    private final CardStatementRepository statements;
    private final StatementTerms terms;
    /** The customer is warned by email when a purchase takes what is owed to this percent of the limit. */
    private final BigDecimal warningPercent;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final CardReplacements replacements;
    private final CardCashback cashback;
    private final CardControls controls;
    private final ChildLinks childLinks;

    /**
     * How statements are worked out. Interest is a yearly percentage, charged monthly; the minimum
     * payment is a percentage of what is owed, but never less than minimumPayment unless less is owed.
     */
    record StatementTerms(BigDecimal annualInterestRate, BigDecimal minimumPaymentPercent, BigDecimal minimumPayment,
            int paymentDays) {
    }

    CardService(CardRepository cards, CardTransactionRepository cardLedger, AccountRepository accounts,
            AccountTransactionRepository accountLedger, CustomerServiceClient customerService,
            RetiredCustomers retiredCustomers, DomainEvents events, CardStatementRepository statements,
            SpendingAlerts spendingAlerts, RoundUps roundUps, CardReplacements replacements, CardCashback cashback,
            CardControls controls,
            ChildLinks childLinks,
            @Value("${bank.cards.max-limit}") BigDecimal maxLimit,
            @Value("${bank.cards.annual-interest-rate}") BigDecimal annualInterestRate,
            @Value("${bank.cards.minimum-payment-percent}") BigDecimal minimumPaymentPercent,
            @Value("${bank.cards.minimum-payment}") BigDecimal minimumPayment,
            @Value("${bank.cards.payment-days}") int paymentDays,
            @Value("${bank.cards.limit-warning-percent}") BigDecimal warningPercent,
            @Value("${bank.transfers.time-zone}") ZoneId timeZone) {
        this.childLinks = childLinks;
        this.replacements = replacements;
        this.cashback = cashback;
        this.controls = controls;
        this.warningPercent = warningPercent;
        this.statements = statements;
        this.terms = new StatementTerms(annualInterestRate, minimumPaymentPercent, minimumPayment, paymentDays);
        this.cards = cards;
        this.cardLedger = cardLedger;
        this.accounts = accounts;
        this.accountLedger = accountLedger;
        this.customerService = customerService;
        this.retiredCustomers = retiredCustomers;
        this.events = events;
        this.spendingAlerts = spendingAlerts;
        this.roundUps = roundUps;
        this.maxLimit = maxLimit;
        this.clock = Clock.system(timeZone);
    }

    /** Staff only. */
    public CardResponse issue(Long customerId, BigDecimal creditLimit) {
        requireAllowedLimit(creditLimit);
        customerService.requireExists(customerId);
        childLinks.refuseIfChild(customerId, "a credit card");
        // A customer being deleted is retired first, so this can't leave a card without an owner.
        retiredCustomers.lock(customerId);
        if (retiredCustomers.isRetired(customerId)) {
            throw new ResourceNotFoundException("Customer " + customerId + " not found.");
        }
        if (cards.countByCustomerIdAndStatusNot(customerId, CardStatus.CLOSED) >= MAX_OPEN_PER_CUSTOMER) {
            throw new ConflictException("A customer can have at most " + MAX_OPEN_PER_CUSTOMER + " cards.");
        }
        LocalDate expiresOn = newExpiryDate();
        String lastFour = newLastFour(null);
        Card card = cards.saveAndFlush(new Card(customerId, lastFour, expiresOn,
                creditLimit.setScale(2), clock.instant(), LocalDate.now(clock)));
        events.record("CARD_ISSUED", auditId(card), Map.of("customerId", customerId, "creditLimit",
                card.getCreditLimit()));
        return CardResponse.from(card);
    }

    /** A customer gets their own; staff one customer's. */
    @Transactional(readOnly = true)
    public List<CardResponse> list(Authentication caller, Long customerId) {
        Long owner = Callers.isStaff(caller) ? customerId : Callers.customerIdOf(caller);
        if (owner == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Say whose cards: customerId=.");
        }
        return cards.findByCustomerIdOrderById(owner).stream().map(CardResponse::from).toList();
    }

    @Transactional(readOnly = true)
    public CardResponse get(Authentication caller, Long id) {
        return CardResponse.from(find(caller, id));
    }

    /** Newest first. */
    @Transactional(readOnly = true)
    public Page<CardTransactionResponse> transactions(Authentication caller, Long id, Pageable pageable) {
        find(caller, id);
        Page<CardTransaction> page = cardLedger.findByCardId(id, pageable);
        Map<Long, String> numbers = accounts.findAllById(page.map(CardTransaction::getAccountId)
                        .filter(accountId -> accountId != null).toSet()).stream()
                .collect(Collectors.toMap(Account::getId, Account::getAccountNumber));
        return page.map(entry -> new CardTransactionResponse(entry.getId(), entry.getType(), entry.getAmount(),
                entry.getOwedAfter(), entry.getMerchant(),
                entry.getAccountId() == null ? null : numbers.get(entry.getAccountId()), entry.getCreatedAt()));
    }

    /** Staff only, standing in for the shops a real card would be used at. */
    /**
     * A purchase. The card's own controls are checked first (see CardControls): one they stop is refused, and the
     * customer is told why, so the refusal is kept although the purchase isn't.
     */
    @Transactional(noRollbackFor = CardPurchaseRefusedException.class)
    public CardResponse purchase(Long id, BigDecimal amount, String merchant, CardControls.Channel channel,
            boolean international) {
        Card card = cards.findForUpdate(id).orElseThrow(() -> notFound(id));
        var refusal = controls.refusal(card.getId(), amount, channel, international);
        if (refusal.isPresent()) {
            events.record("CARD_PURCHASE_BLOCKED", auditId(card), Map.of("customerId", card.getCustomerId(),
                    "amount", amount, "accountEnding", card.getLastFour(), "reason", refusal.get()));
            // Behind an Idempotency-Key a refusal would otherwise be undone, and the customer never told.
            IdempotencyFilter.keepChangesOnFailure();
            throw new CardPurchaseRefusedException(refusal.get());
        }
        boolean wasBelowWarning = !nearlyFull(card);
        card.purchase(amount, LocalDate.now(clock));
        Card saved = cards.saveAndFlush(card);
        cashback.purchased(cardLedger.save(CardTransaction.purchase(saved, amount, merchant.strip(), clock.instant())));
        // accountEnding is the card's last four digits, which the transaction email shows. The shop's
        // name stays out of events, like other free text.
        events.record("CARD_PURCHASE", auditId(saved), Map.of("customerId", saved.getCustomerId(),
                "amount", amount, "owedAfter", saved.getOwed(), "accountEnding", saved.getLastFour()));
        // Once per crossing: the customer hears again only after paying it back down below the line.
        if (wasBelowWarning && nearlyFull(saved)) {
            events.record("CARD_LIMIT_NEARLY_REACHED", auditId(saved), Map.of("customerId", saved.getCustomerId(),
                    "amount", saved.getOwed(), "creditLimit", saved.getCreditLimit(),
                    "accountEnding", saved.getLastFour()));
        }
        return CardResponse.from(saved);
    }

    /** Pays the card from one of its owner's accounts. Not enough money there is a 422, and nothing changes. */
    public CardResponse pay(Authentication caller, Long id, Long fromAccountId, BigDecimal amount) {
        Card card = findForUpdate(caller, id);
        Account account = accounts.findById(fromAccountId)
                .filter(found -> found.getCustomerId().equals(card.getCustomerId()))
                .orElseThrow(() -> new ResourceNotFoundException("Account " + fromAccountId + " not found."));
        ExchangeRates.requireHome(account.getCurrency(), "card payments");
        card.payment(amount);
        account.withdraw(amount);
        Account savedAccount = accounts.saveAndFlush(account);
        accountLedger.save(AccountTransaction.forCardPayment(savedAccount, amount, card.getId()));
        Card saved = cards.saveAndFlush(card);
        cardLedger.save(CardTransaction.payment(saved, amount, fromAccountId, clock.instant()));
        events.record("CARD_PAID", auditId(saved), Map.of("customerId", saved.getCustomerId(), "amount", amount,
                "owedAfter", saved.getOwed(), "accountId", fromAccountId));
        String number = savedAccount.getAccountNumber();
        events.record("CARD_PAYMENT_TAKEN", savedAccount.getId(), Map.of("amount", amount,
                "balanceAfter", savedAccount.getBalance(), "cardId", saved.getId(),
                "customerId", saved.getCustomerId(), "accountEnding", number.substring(number.length() - 4)));
        spendingAlerts.moneyWentOut(savedAccount);
        roundUps.moneyWentOut(savedAccount, amount, null);
        return CardResponse.from(saved);
    }

    /**
     * Refunds a disputed purchase as far as something is still owed on the card, and takes back its cashback if
     * that is not paid yet. Returns how much came off the card; the caller refunds the rest elsewhere, in the
     * same database transaction.
     */
    public BigDecimal refund(Long cardId, Long purchaseId, BigDecimal amount) {
        Card card = cards.findForUpdate(cardId).orElseThrow(() -> notFound(cardId));
        BigDecimal used = card.refund(amount);
        if (used.signum() > 0) {
            Card saved = cards.saveAndFlush(card);
            cardLedger.save(CardTransaction.refund(saved, used, clock.instant()));
            events.record("CARD_REFUNDED", auditId(saved), Map.of("customerId", saved.getCustomerId(), "amount", used,
                    "owedAfter", saved.getOwed()));
        }
        cashback.refunded(purchaseId);
        return used;
    }

    public CardResponse freeze(Authentication caller, Long id) {
        Card card = findForUpdate(caller, id);
        card.freeze();
        return save(card, "CARD_FROZEN");
    }

    public CardResponse unfreeze(Authentication caller, Long id) {
        Card card = findForUpdate(caller, id);
        card.unfreeze();
        return save(card, "CARD_UNFROZEN");
    }

    /**
     * Freezes every active card the customer has, for when a wallet or phone is lost. Each card still
     * gets its own CARD_FROZEN for the audit log, marked as one of several, and one ALL_CARDS_FROZEN
     * tells the customer about them together. Cards already frozen or closed are left as they are.
     * Returns all the customer's cards.
     */
    public List<CardResponse> freezeAll(Authentication caller, Long customerId) {
        Long owner = Callers.isStaff(caller) ? customerId : Callers.customerIdOf(caller);
        if (owner == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Say whose cards: customerId=.");
        }
        List<String> endings = new ArrayList<>();
        for (Card card : cards.findActiveForUpdate(owner)) {
            card.freeze();
            Card saved = cards.saveAndFlush(card);
            events.record("CARD_FROZEN", auditId(saved), Map.of("customerId", owner,
                    "cardEnding", saved.getLastFour(), "together", true));
            endings.add(saved.getLastFour());
        }
        if (!endings.isEmpty()) {
            events.record("ALL_CARDS_FROZEN", "customer-" + owner, Map.of("customerId", owner,
                    "cardEndings", endings));
        }
        return cards.findByCustomerIdOrderById(owner).stream().map(CardResponse::from).toList();
    }

    /**
     * Gives a card reported lost, stolen or damaged a new number and expiry date: the old number never works
     * again. What is owed, the limit, statements and activity all stay with the card. The customer is told,
     * even with transaction emails off, in case they did not ask for it.
     */
    public CardResponse replace(Authentication caller, Long id, CardReplacements.Reason reason) {
        Card card = findForUpdate(caller, id);
        String oldLastFour = card.getLastFour();
        card.replace(newLastFour(oldLastFour), newExpiryDate());
        Card saved = cards.saveAndFlush(card);
        replacements.record(saved.getId(), oldLastFour, saved.getLastFour(), reason, clock.instant());
        events.record("CARD_REPLACED", auditId(saved), Map.of("customerId", saved.getCustomerId(),
                "oldCardEnding", oldLastFour, "cardEnding", saved.getLastFour(), "reason", reason.name()));
        return CardResponse.from(saved);
    }

    /** The numbers a card used to have, newest first. */
    @Transactional(readOnly = true)
    public List<CardDtos.ReplacementResponse> replacements(Authentication caller, Long id) {
        find(caller, id);
        return replacements.of(id).stream().map(CardDtos.ReplacementResponse::from).toList();
    }

    private LocalDate newExpiryDate() {
        return YearMonth.now(clock).plusYears(YEARS_VALID).atEndOfMonth();
    }

    /** Four random digits, different from the number being replaced if there is one. */
    private String newLastFour(String replacing) {
        String lastFour;
        do {
            lastFour = String.format(Locale.ROOT, "%04d", random.nextInt(10_000));
        } while (lastFour.equals(replacing));
        return lastFour;
    }

    /** Staff only. */
    /** The customer for their own card, or staff. Recorded in the audit log. */
    public CardControls.Controls setControls(Authentication caller, Long id, boolean online, boolean international,
            boolean contactless, BigDecimal monthlyCap) {
        Card card = findForUpdate(caller, id);
        controls.set(card.getId(), online, international, contactless, monthlyCap);
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("customerId", card.getCustomerId());
        data.put("online", online);
        data.put("international", international);
        data.put("contactless", contactless);
        if (monthlyCap != null) {
            data.put("monthlyCap", monthlyCap);
        }
        events.record("CARD_CONTROLS_CHANGED", auditId(card), data);
        return controls.of(card.getId());
    }

    @Transactional(readOnly = true)
    public CardControls.Controls controls(Authentication caller, Long id) {
        Card card = cards.findById(id).filter(found -> mayUse(caller, found)).orElseThrow(() -> notFound(id));
        return controls.of(card.getId());
    }

    public CardResponse changeLimit(Long id, BigDecimal creditLimit) {
        requireAllowedLimit(creditLimit);
        Card card = cards.findForUpdate(id).orElseThrow(() -> notFound(id));
        card.changeLimit(creditLimit.setScale(2));
        Card saved = cards.saveAndFlush(card);
        events.record("CARD_LIMIT_CHANGED", auditId(saved), Map.of("customerId", saved.getCustomerId(),
                "creditLimit", saved.getCreditLimit()));
        return CardResponse.from(saved);
    }

    /** Staff only, once nothing is owed. */
    public CardResponse close(Long id) {
        Card card = cards.findForUpdate(id).orElseThrow(() -> notFound(id));
        card.close(clock.instant());
        return save(card, "CARD_CLOSED");
    }

    /** Newest first. paidSince is what was paid after each statement, up to the next one or now. */
    @Transactional(readOnly = true)
    public Page<CardStatementResponse> statements(Authentication caller, Long id, Pageable pageable) {
        find(caller, id);
        Instant now = clock.instant();
        return statements.findByCardId(id, pageable).map(statement -> {
            Instant until = statements.findFirstByCardIdAndIdGreaterThanOrderByIdAsc(id, statement.getId())
                    .map(CardStatement::getCreatedAt).orElse(now);
            return CardStatementResponse.from(statement, cardLedger.paidBetween(id, statement.getCreatedAt(), until));
        });
    }

    /**
     * One statement as a PDF, with every purchase, payment and interest charge since the statement
     * before it. Those entries add up from the previous balance to this one.
     */
    @Transactional(readOnly = true)
    public AccountStatements.File statementPdf(Authentication caller, Long id, Long statementId) {
        Card card = find(caller, id);
        CardStatement statement = statements.findById(statementId)
                .filter(found -> found.getCardId().equals(id))
                .orElseThrow(() -> new ResourceNotFoundException("Statement " + statementId + " not found."));
        Optional<CardStatement> previous = statements.findFirstByCardIdAndIdLessThanOrderByIdDesc(id, statementId);
        Instant after = previous.map(CardStatement::getCreatedAt).orElse(Instant.EPOCH);
        BigDecimal previousBalance = previous.map(CardStatement::getBalance).orElse(BigDecimal.ZERO.setScale(2));
        List<CardTransaction> entries = cardLedger.findBetween(id, after, statement.getCreatedAt());
        Map<Long, String> numbers = accounts.findAllById(entries.stream().map(CardTransaction::getAccountId)
                        .filter(accountId -> accountId != null).toList()).stream()
                .collect(Collectors.toMap(Account::getId, Account::getAccountNumber));

        BigDecimal purchases = BigDecimal.ZERO.setScale(2);
        BigDecimal payments = BigDecimal.ZERO.setScale(2);
        BigDecimal refunds = BigDecimal.ZERO.setScale(2);
        StatementPdf pdf = new StatementPdf("Credit card statement");
        customerService.nameOf(card.getCustomerId()).ifPresent(name -> pdf.detail("Name", name));
        pdf.detail("Card", "**** **** **** " + card.getLastFour())
                .detail("Period", StatementPdf.day(statement.getPeriodStart()) + " to "
                        + StatementPdf.day(statement.getPeriodEnd()))
                .detail("Credit limit", StatementPdf.money(card.getCreditLimit()))
                .table("Transactions", "No purchases or payments in this period.",
                        new Column("Date", 1.2f, false), new Column("Description", 3.4f, false),
                        new Column("Charged", 1.3f, true), new Column("Paid", 1.3f, true),
                        new Column("Owed", 1.3f, true));
        for (CardTransaction entry : entries) {
            boolean isPayment = entry.getType() == CardTransaction.Type.PAYMENT
                    || entry.getType() == CardTransaction.Type.REFUND;
            if (entry.getType() == CardTransaction.Type.PAYMENT) {
                payments = payments.add(entry.getAmount());
            } else if (entry.getType() == CardTransaction.Type.REFUND) {
                refunds = refunds.add(entry.getAmount());
            } else if (entry.getType() == CardTransaction.Type.PURCHASE) {
                purchases = purchases.add(entry.getAmount());
            }
            String what = switch (entry.getType()) {
                case PURCHASE -> entry.getMerchant();
                case PAYMENT -> entry.getAccountId() != null && numbers.containsKey(entry.getAccountId())
                        ? "Payment from account " + StatementPdf.ending(numbers.get(entry.getAccountId()))
                        : "Payment";
                case INTEREST -> "Interest";
                case REFUND -> "Refund of a disputed purchase";
            };
            pdf.row(StatementPdf.day(LocalDate.ofInstant(entry.getCreatedAt(), clock.getZone())), what,
                    isPayment ? "" : StatementPdf.money(entry.getAmount()),
                    isPayment ? StatementPdf.money(entry.getAmount()) : "",
                    StatementPdf.money(entry.getOwedAfter()));
        }
        pdf.summary("Owed at the last statement", StatementPdf.money(previousBalance))
                .summary("Purchases", StatementPdf.money(purchases))
                .summary("Interest", StatementPdf.money(statement.getInterest()))
                .summary("Payments", StatementPdf.money(payments));
        if (refunds.signum() > 0) {
            pdf.summary("Refunds", StatementPdf.money(refunds));
        }
        pdf.summary("Owed now", StatementPdf.money(statement.getBalance()))
                .summary("Minimum payment", StatementPdf.money(statement.getMinimumPayment())
                        + ", due by " + StatementPdf.day(statement.getDueOn()))
                .footnote("Pay the whole amount owed by the due date and no interest is added. "
                        + "If anything here looks wrong, please contact the bank through Help.");
        return new AccountStatements.File("card-" + card.getLastFour() + "-statement-" + statement.getPeriodEnd()
                + ".pdf", pdf.toBytes());
    }

    public List<Long> cardIdsWithStatementDue() {
        return cards.findIdsWithStatementDueBy(LocalDate.now(clock));
    }

    /**
     * Makes the card's statement due on its nextStatementOn, if it is still due. When the statement before
     * wasn't paid in full since it was made, a month's interest is added on the part still unpaid first, so
     * the new statement includes it. Purchases made since the last statement are free of interest until
     * the next one. Returns whether a statement was made.
     */
    public boolean makeDueStatement(Long id) {
        LocalDate today = LocalDate.now(clock);
        Card card = cards.findForUpdate(id).orElse(null);
        if (card == null || card.getStatus() == CardStatus.CLOSED || card.getNextStatementOn().isAfter(today)) {
            return false;
        }
        Instant now = clock.instant();
        LocalDate statementOn = card.getNextStatementOn();
        Optional<CardStatement> previous = statements.findFirstByCardIdOrderByIdDesc(id);
        BigDecimal interest = previous.map(last -> interestOn(last
                        .getBalance().subtract(cardLedger.paidBetween(id, last.getCreatedAt(), now))
                        .max(BigDecimal.ZERO).min(card.getOwed())))
                .orElse(BigDecimal.ZERO.setScale(2));
        if (interest.signum() > 0) {
            card.addInterest(interest);
        }
        card.statementMade();
        Card saved = cards.saveAndFlush(card);
        if (interest.signum() > 0) {
            cardLedger.save(CardTransaction.interest(saved, interest, now));
        }

        BigDecimal balance = saved.getOwed();
        BigDecimal minimum = minimumPaymentFor(balance);
        LocalDate periodEnd = statementOn.minusDays(1);
        LocalDate periodStart = previous.map(last -> last.getPeriodEnd().plusDays(1))
                .orElse(LocalDate.ofInstant(saved.getCreatedAt(), clock.getZone()));
        if (periodStart.isAfter(periodEnd)) {
            periodStart = periodEnd;
        }
        LocalDate dueOn = statementOn.plusDays(terms.paymentDays());
        statements.save(new CardStatement(id, periodStart, periodEnd, interest, balance, minimum, dueOn, now));
        // amount and accountEnding are what the statement email shows, as for other card emails.
        events.record("CARD_STATEMENT", auditId(saved), Map.of("customerId", saved.getCustomerId(),
                "amount", balance, "interest", interest, "minimumPayment", minimum, "dueOn", dueOn.toString(),
                "accountEnding", saved.getLastFour()));
        return true;
    }

    private BigDecimal interestOn(BigDecimal unpaid) {
        return unpaid.multiply(terms.annualInterestRate()).divide(BigDecimal.valueOf(1200), 2, RoundingMode.HALF_UP);
    }

    BigDecimal minimumPaymentFor(BigDecimal balance) {
        BigDecimal share = balance.multiply(terms.minimumPaymentPercent()).divide(BigDecimal.valueOf(100), 2,
                RoundingMode.HALF_UP);
        return share.max(terms.minimumPayment()).min(balance).setScale(2, RoundingMode.HALF_UP);
    }

    /** cardEnding lets the customer's email and notification say which card. */
    private CardResponse save(Card card, String event) {
        Card saved = cards.saveAndFlush(card);
        events.record(event, auditId(saved), Map.of("customerId", saved.getCustomerId(),
                "cardEnding", saved.getLastFour()));
        return CardResponse.from(saved);
    }

    /** Whether what is owed has reached the warning share of the card's limit. */
    private boolean nearlyFull(Card card) {
        return card.getOwed().multiply(BigDecimal.valueOf(100))
                .compareTo(card.getCreditLimit().multiply(warningPercent)) >= 0;
    }

    private void requireAllowedLimit(BigDecimal creditLimit) {
        if (creditLimit.compareTo(maxLimit) > 0) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "A card's limit can be at most " + maxLimit.toPlainString() + ".");
        }
    }

    private Card find(Authentication caller, Long id) {
        return cards.findById(id).filter(found -> mayUse(caller, found)).orElseThrow(() -> notFound(id));
    }

    private Card findForUpdate(Authentication caller, Long id) {
        return cards.findForUpdate(id).filter(found -> mayUse(caller, found)).orElseThrow(() -> notFound(id));
    }

    private static boolean mayUse(Authentication caller, Card card) {
        return Callers.canViewCustomer(caller, card.getCustomerId());
    }

    /** Card and account ids can be the same number, so the audit log and events name cards "card-<id>". */
    static String auditId(Card card) {
        return "card-" + card.getId();
    }

    private static ResourceNotFoundException notFound(Long id) {
        return new ResourceNotFoundException("Card " + id + " not found.");
    }
}
