package com.bank.account;

import com.bank.account.card.CardRepository;
import com.bank.account.child.ChildLinks;
import com.bank.account.currency.ExchangeRates;
import com.bank.account.card.CardStatus;
import com.bank.account.dto.AccountResponse;
import com.bank.account.dto.CreateAccountRequest;
import com.bank.account.dto.TransactionResponse;
import com.bank.account.loan.LoanRepository;
import com.bank.account.loan.LoanStatus;
import com.bank.account.roundup.RoundUps;
import com.bank.account.scheduled.ScheduledPayment;
import com.bank.account.scheduled.ScheduledPaymentRepository;
import com.bank.account.spending.SpendingAlerts;
import com.bank.common.ConflictException;
import com.bank.common.ResourceNotFoundException;
import com.bank.common.events.DomainEvents;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@RequiredArgsConstructor
@Transactional
public class AccountService {

    private static final long ACCOUNT_NUMBER_BOUND = 1_000_000_000_000L; // 12 digits
    static final int MAX_JOINT_HOLDERS = 3;

    private final AccountRepository accountRepository;
    private final AccountTransactionRepository transactionRepository;
    private final RetiredCustomers retiredCustomers;
    private final CustomerServiceClient customerService;
    private final DomainEvents events;
    private final LoanRepository loanRepository;
    private final CardRepository cardRepository;
    private final ScheduledPaymentRepository scheduledPayments;
    private final SpendingAlerts spendingAlerts;
    private final RoundUps roundUps;
    private final AccountHolderRepository holderRepository;
    private final ChildLinks childLinks;
    private final ExchangeRates rates;
    private final SecureRandom random = new SecureRandom();

    public AccountResponse create(CreateAccountRequest request) {
        Long customerId = request.customerId();
        customerService.requireExists(customerId);
        // A customer being deleted is retired first, so this cannot leave an account without an owner.
        retiredCustomers.lock(customerId);
        if (retiredCustomers.isRetired(customerId)) {
            throw new ResourceNotFoundException("Customer " + customerId + " not found.");
        }
        String currency = request.currencyOrHome();
        // Refused while the currency has no rate: every account in a currency must have one.
        rates.inrPerUnit(currency);
        Account account = new Account(customerId, generateAccountNumber(), request.type(), currency);
        Account saved = accountRepository.saveAndFlush(account);
        events.record("ACCOUNT_OPENED", saved.getId(),
                Map.of("customerId", customerId, "type", saved.getType().name(), "currency", currency));
        return AccountResponse.from(saved);
    }

    @Transactional(readOnly = true)
    public AccountResponse get(Long id) {
        return withHolders(List.of(AccountResponse.from(findAccount(id)))).getFirst();
    }

    @Transactional(readOnly = true)
    public AccountResponse getByNumber(String accountNumber) {
        return accountRepository.findByAccountNumber(accountNumber)
                .map(AccountResponse::from)
                .orElseThrow(() -> new ResourceNotFoundException("No account has the number " + accountNumber + "."));
    }

    @Transactional(readOnly = true)
    public Page<AccountResponse> list(Long customerId, Pageable pageable) {
        Page<Account> accounts = customerId == null
                ? accountRepository.findAll(pageable)
                : accountRepository.findOwnedOrHeld(customerId, pageable);
        Page<AccountResponse> page = accounts.map(AccountResponse::from);
        return new PageImpl<>(withHolders(page.getContent()), pageable, page.getTotalElements());
    }

    /** Fills in each account's joint holders, with one query for them all. */
    private List<AccountResponse> withHolders(List<AccountResponse> accounts) {
        if (accounts.isEmpty()) {
            return accounts;
        }
        Map<Long, List<Long>> holders = new HashMap<>();
        holderRepository.findByAccountIdInOrderByAddedAt(accounts.stream().map(AccountResponse::id).toList())
                .forEach(holder -> holders.computeIfAbsent(holder.getAccountId(), key -> new ArrayList<>())
                        .add(holder.getCustomerId()));
        return accounts.stream()
                .map(account -> account.withJointHolders(holders.getOrDefault(account.id(), List.of())))
                .toList();
    }

    /**
     * Staff make the account joint with another customer, who can then see it and use it as the owner can.
     * Up to {@value #MAX_JOINT_HOLDERS} besides the owner.
     */
    public AccountResponse addHolder(Long id, Long customerId) {
        Account account = findAccount(id);
        if (account.getCustomerId().equals(customerId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "This customer already owns the account.");
        }
        customerService.requireExists(customerId);
        retiredCustomers.lock(customerId);
        if (retiredCustomers.isRetired(customerId)) {
            throw new ResourceNotFoundException("Customer " + customerId + " not found.");
        }
        if (holderRepository.existsById(new AccountHolder.Key(id, customerId))) {
            throw new ConflictException("This customer already holds the account.");
        }
        if (holderRepository.countByAccountId(id) >= MAX_JOINT_HOLDERS) {
            throw new ConflictException("An account can have " + MAX_JOINT_HOLDERS + " joint holders besides its owner.");
        }
        holderRepository.saveAndFlush(new AccountHolder(id, customerId, Instant.now()));
        events.record("JOINT_HOLDER_ADDED", id, Map.of("customerId", account.getCustomerId(),
                "holderCustomerId", customerId));
        return get(id);
    }

    /** Staff take a joint holder off the account. The owner can't be taken off. */
    public AccountResponse removeHolder(Long id, Long customerId) {
        Account account = findAccount(id);
        AccountHolder.Key key = new AccountHolder.Key(id, customerId);
        if (!holderRepository.existsById(key)) {
            throw new ResourceNotFoundException("Customer " + customerId + " does not hold this account jointly.");
        }
        holderRepository.deleteById(key);
        events.record("JOINT_HOLDER_REMOVED", id, Map.of("customerId", account.getCustomerId(),
                "holderCustomerId", customerId));
        return get(id);
    }

    /** Gives the account a name, or removes it with null. The name stays out of events, like other free text. */
    public AccountResponse rename(Long id, String nickname) {
        Account account = findAccount(id);
        account.nickname(nickname);
        Account saved = accountRepository.saveAndFlush(account);
        events.record(saved.getNickname() == null ? "ACCOUNT_NICKNAME_REMOVED" : "ACCOUNT_NICKNAME_SET", saved.getId(),
                Map.of("customerId", saved.getCustomerId()));
        return AccountResponse.from(saved);
    }

    public AccountResponse deposit(Long id, BigDecimal amount) {
        Account account = findAccount(id);
        account.deposit(amount);
        return saveWithLedgerEntry(account, TransactionType.DEPOSIT, amount);
    }

    public AccountResponse withdraw(Long id, BigDecimal amount) {
        Account account = findAccount(id);
        account.withdraw(amount);
        return saveWithLedgerEntry(account, TransactionType.WITHDRAWAL, amount);
    }

    /**
     * Both sides share one database transaction, so money is never taken without arriving.
     *
     * <p>The lower account id is always updated first. Otherwise A to B and B to A at the same moment
     * could each hold the row the other needs and deadlock; this way the later one gets a clean 409.
     * Each side is changed only just before it is flushed, so that a flush writes only that side.
     */
    public AccountResponse transfer(Long id, String toAccountNumber, BigDecimal amount) {
        return transfer(id, toAccountNumber, amount, null);
    }

    /** sentBy is the customer who sent the transfer themselves (it counts towards their daily limit), or null for staff. */
    AccountResponse transfer(Long id, String toAccountNumber, BigDecimal amount, Long sentBy) {
        Account from = findAccount(id);
        Account to = accountRepository.findByAccountNumber(toAccountNumber)
                .orElseThrow(() -> new ResourceNotFoundException("No account has the number " + toAccountNumber + "."));
        if (from.getId().equals(to.getId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "An account cannot transfer to itself.");
        }
        UUID transferId = UUID.randomUUID();
        // Between currencies, what arrives is converted, at the rate staff set less the margin.
        ExchangeRates.Conversion conversion = rates.convert(from.getCurrency(), to.getCurrency(), amount);
        if (from.getId() < to.getId()) {
            sendTransfer(from, to, amount, transferId, sentBy);
            receiveTransfer(to, from, conversion, transferId, sentBy);
        } else {
            receiveTransfer(to, from, conversion, transferId, sentBy);
            sendTransfer(from, to, amount, transferId, sentBy);
        }
        roundUps.moneyWentOut(from, amount, to.getAccountNumber());
        return AccountResponse.from(from);
    }

    private void sendTransfer(Account from, Account to, BigDecimal amount, UUID transferId, Long sentBy) {
        from.withdraw(amount);
        saveTransferSide(from, to, TransactionType.TRANSFER_OUT, "TRANSFER_SENT", amount, transferId, sentBy, null);
    }

    private void receiveTransfer(Account to, Account from, ExchangeRates.Conversion conversion, UUID transferId,
            Long sentBy) {
        to.deposit(conversion.converted());
        saveTransferSide(to, from, TransactionType.TRANSFER_IN, "TRANSFER_RECEIVED", conversion.converted(), transferId,
                sentBy, conversion);
    }

    /** conversion: on the arriving side of a transfer between currencies; null otherwise. */
    private void saveTransferSide(Account account, Account other, TransactionType type, String event,
            BigDecimal amount, UUID transferId, Long sentBy, ExchangeRates.Conversion conversion) {
        Account saved = accountRepository.saveAndFlush(account);
        AccountTransaction entry = new AccountTransaction(saved, type, amount, transferId, other.getAccountNumber(), sentBy);
        if (conversion != null && conversion.converts()) {
            entry.convertedFrom(conversion.amount(), conversion.fromCurrency(), conversion.rate());
        }
        transactionRepository.save(entry);
        Map<String, Object> data = new HashMap<>(Map.of("amount", amount, "balanceAfter", saved.getBalance(),
                "transferId", transferId.toString(), "otherAccountId", other.getId(),
                "customerId", saved.getCustomerId(), "accountEnding", accountEnding(saved), "currency", saved.getCurrency()));
        if (conversion != null && conversion.converts()) {
            data.put("originalAmount", conversion.amount());
            data.put("originalCurrency", conversion.fromCurrency());
        }
        events.record(event, saved.getId(), data);
        if (type == TransactionType.TRANSFER_OUT) {
            spendingAlerts.moneyWentOut(saved);
        }
    }

    @Transactional(readOnly = true)
    public Page<TransactionResponse> listTransactions(Long id, Pageable pageable) {
        findAccount(id); // an unknown account is a 404, not an empty history
        return transactionRepository.findByAccountId(id, pageable).map(TransactionResponse::from);
    }

    public void delete(Long id) {
        Account account = findAccount(id);
        if (!account.hasZeroBalance()) {
            throw new ConflictException("An account can only be deleted when its balance is zero.");
        }
        if (transactionRepository.existsByAccountId(id)) {
            throw new ConflictException("An account with transaction history cannot be deleted.");
        }
        if (loanRepository.existsByAccountIdAndStatusIn(id, EnumSet.of(LoanStatus.REQUESTED, LoanStatus.ACTIVE))) {
            throw new ConflictException("This account has a loan request waiting. Cancel or reject it first.");
        }
        if (scheduledPayments.existsByFromAccountIdAndStatus(id, ScheduledPayment.Status.ACTIVE)) {
            throw new ConflictException("This account has scheduled payments. Cancel them first.");
        }
        accountRepository.delete(account);
        events.record("ACCOUNT_CLOSED", id, Map.of("customerId", account.getCustomerId()));
    }

    /** Part of deleting a customer: from here on they cannot get new accounts. Safe to repeat. */
    public void retireCustomer(Long customerId) {
        retiredCustomers.lock(customerId);
        if (accountRepository.existsByCustomerId(customerId)) {
            throw new ConflictException("Customer " + customerId + " still has accounts.");
        }
        if (holderRepository.existsByCustomerId(customerId)) {
            throw new ConflictException("Customer " + customerId + " still holds a joint account.");
        }
        if (cardRepository.existsByCustomerIdAndStatusNot(customerId, CardStatus.CLOSED)) {
            throw new ConflictException("Customer " + customerId + " still has an open credit card.");
        }
        childLinks.refuseIfLinked(customerId);
        retiredCustomers.add(customerId);
    }

    /**
     * Flushes the balance first: if the optimistic lock or a constraint fails, no ledger entry is
     * written. Both writes share one database transaction, so they commit or roll back together.
     */
    private AccountResponse saveWithLedgerEntry(Account account, TransactionType type, BigDecimal amount) {
        Account saved = accountRepository.saveAndFlush(account);
        transactionRepository.save(new AccountTransaction(saved, type, amount));
        events.record(type == TransactionType.DEPOSIT ? "MONEY_DEPOSITED" : "MONEY_WITHDRAWN", saved.getId(),
                Map.of("amount", amount, "balanceAfter", saved.getBalance(),
                        "customerId", saved.getCustomerId(), "accountEnding", accountEnding(saved),
                        "currency", saved.getCurrency()));
        if (type == TransactionType.WITHDRAWAL) {
            spendingAlerts.moneyWentOut(saved);
            roundUps.moneyWentOut(saved, amount, null);
        }
        return AccountResponse.from(saved);
    }

    /** Last four digits only, because events are copied to Kafka and Elasticsearch. */
    private static String accountEnding(Account account) {
        String number = account.getAccountNumber();
        return number.substring(number.length() - 4);
    }

    private Account findAccount(Long id) {
        return accountRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Account " + id + " not found."));
    }

    /** A collision is very unlikely. If one happens, the unique constraint rejects it with a 409. */
    private String generateAccountNumber() {
        return String.format(Locale.ROOT, "%012d", random.nextLong(ACCOUNT_NUMBER_BOUND));
    }
}
