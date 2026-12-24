package com.bank.account;

import com.bank.account.approval.Approvals;
import com.bank.account.category.TransactionCategories;
import com.bank.account.dto.AccountResponse;
import com.bank.account.dto.CreateAccountRequest;
import com.bank.account.dto.HolderRequest;
import com.bank.account.dto.MoneyRequest;
import com.bank.account.dto.NicknameRequest;
import com.bank.account.dto.TransactionResponse;
import com.bank.account.dto.TransferAllowanceResponse;
import com.bank.account.dto.TransferRequest;
import com.bank.account.overdraft.Overdrafts;
import com.bank.account.savings.SavingsInterest;
import com.bank.account.statement.StatementCsv;
import com.bank.account.statement.StatementPdf;
import com.bank.common.security.Callers;
import jakarta.validation.Valid;
import java.math.BigDecimal;
import java.util.Map;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.data.web.PagedModel;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/accounts")
@RequiredArgsConstructor
public class AccountController {

    private final AccountService accountService;
    private final CustomerTransfers customerTransfers;
    private final AccountStatements accountStatements;
    private final SavingsInterest savingsInterest;
    private final TransactionSearch transactionSearch;
    private final TransactionCategories categories;
    private final Overdrafts overdrafts;
    private final Approvals approvals;

    @PostMapping
    public ResponseEntity<AccountResponse> create(@Valid @RequestBody CreateAccountRequest request) {
        AccountResponse created = accountService.create(request);
        return ResponseEntity.created(URI.create("/api/accounts/" + created.id())).body(created);
    }

    @PreAuthorize("@access.canViewCustomer(authentication, #customerId)")
    @GetMapping
    public PagedModel<AccountResponse> list(
            @RequestParam(required = false) Long customerId,
            @PageableDefault(sort = "id") Pageable pageable) {
        return new PagedModel<>(accountService.list(customerId, pageable));
    }

    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @GetMapping("/{id}")
    public AccountResponse get(@PathVariable Long id) {
        AccountResponse account = accountService.get(id);
        return account.type() == AccountType.SAVINGS
                ? account.withAnnualInterestRate(savingsInterest.annualRate())
                : account.overdraftLimit().signum() > 0 ? account.withAnnualInterestRate(overdrafts.annualRate())
                : account;
    }

    /** For staff finding an account from its number. Customers see their own accounts in the list. */
    @PreAuthorize("hasRole('STAFF')")
    @GetMapping("/by-number/{accountNumber:\\d{12}}")
    public AccountResponse getByNumber(@PathVariable String accountNumber) {
        return accountService.getByNumber(accountNumber);
    }

    /** The account's owner or staff give it a name, shown instead of its type. */
    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @PutMapping("/{id}/nickname")
    public AccountResponse rename(@PathVariable Long id, @Valid @RequestBody NicknameRequest request) {
        return accountService.rename(id, request.nickname());
    }

    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @DeleteMapping("/{id}/nickname")
    public AccountResponse removeNickname(@PathVariable Long id) {
        return accountService.rename(id, null);
    }

    /** Staff make the account joint with another customer. Staff only; see SecurityConfig. */
    @PostMapping("/{id}/holders")
    public AccountResponse addHolder(@PathVariable Long id, @Valid @RequestBody HolderRequest request) {
        return accountService.addHolder(id, request.customerId());
    }

    @DeleteMapping("/{id}/holders/{customerId}")
    public AccountResponse removeHolder(@PathVariable Long id, @PathVariable Long customerId) {
        return accountService.removeHolder(id, customerId);
    }

    /** Staff only. A big one waits for a second member of staff (202 with the request); see Approvals. */
    @PostMapping("/{id}/deposit")
    public ResponseEntity<?> deposit(@PathVariable Long id, @Valid @RequestBody MoneyRequest request,
            Authentication caller) {
        if (approvals.neededForMoney(id, request.amount())) {
            AccountResponse account = accountService.get(id);
            return approvals.ask(caller, Approvals.Kind.DEPOSIT, account.customerId(),
                    Map.of("accountId", id, "amount", request.amount()), "Deposit of " + money(request.amount(), account)
                            + " into account " + account.accountNumber());
        }
        return ResponseEntity.ok(accountService.deposit(id, request.amount()));
    }

    /** Staff only. A big one waits for a second member of staff, as deposits do. */
    @PostMapping("/{id}/withdraw")
    public ResponseEntity<?> withdraw(@PathVariable Long id, @Valid @RequestBody MoneyRequest request,
            Authentication caller) {
        if (approvals.neededForMoney(id, request.amount())) {
            AccountResponse account = accountService.get(id);
            return approvals.ask(caller, Approvals.Kind.WITHDRAWAL, account.customerId(),
                    Map.of("accountId", id, "amount", request.amount()), "Withdrawal of "
                            + money(request.amount(), account) + " from account " + account.accountNumber());
        }
        return ResponseEntity.ok(accountService.withdraw(id, request.amount()));
    }

    /**
     * Answers with the account the money left. Staff may send from any account, without a limit; a
     * customer only from their own accounts, up to their daily limit.
     */
    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @PostMapping("/{id}/transfer")
    public ResponseEntity<?> transfer(@PathVariable Long id, @Valid @RequestBody TransferRequest request,
            Authentication authentication) {
        if (Callers.isStaff(authentication)) {
            // A big one waits for a second member of staff; see Approvals.
            if (approvals.neededForMoney(id, request.amount())) {
                AccountResponse account = accountService.get(id);
                return approvals.ask(authentication, Approvals.Kind.TRANSFER, account.customerId(),
                        Map.of("accountId", id, "toAccountNumber", request.toAccountNumber(), "amount", request.amount()),
                        "Transfer of " + money(request.amount(), account) + " from account " + account.accountNumber()
                                + " to " + request.toAccountNumber());
            }
            return ResponseEntity.ok(accountService.transfer(id, request.toAccountNumber(), request.amount()));
        }
        return ResponseEntity.ok(customerTransfers.sendFromApp(Callers.customerIdOf(authentication), id, request));
    }

    /** For an approval's summary: the amount with its currency. */
    private static String money(BigDecimal amount, AccountResponse account) {
        return amount.toPlainString() + " " + account.currency();
    }

    /** How much the account's owner may still send by transfer today. */
    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @GetMapping("/{id}/transfer-allowance")
    public TransferAllowanceResponse transferAllowance(@PathVariable Long id, Authentication authentication) {
        return customerTransfers.allowance(id, Callers.isStaff(authentication) ? null : Callers.customerIdOf(authentication));
    }

    /**
     * Newest entries first unless a sort parameter says otherwise. The other parameters narrow the list:
     * direction=IN|OUT, type= (repeatable), from= and to= (days, both included), minAmount=, maxAmount=,
     * and accountNumber= (repeatable; part of the other account's number in a transfer).
     */
    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @GetMapping("/{id}/transactions")
    public PagedModel<TransactionResponse> listTransactions(
            @PathVariable Long id,
            @RequestParam(required = false) TransactionSearch.Direction direction,
            @RequestParam(name = "type", required = false) List<TransactionType> types,
            @RequestParam(required = false) LocalDate from,
            @RequestParam(required = false) LocalDate to,
            @RequestParam(required = false) BigDecimal minAmount,
            @RequestParam(required = false) BigDecimal maxAmount,
            @RequestParam(name = "accountNumber", required = false) List<String> accountNumbers,
            @PageableDefault(sort = "id", direction = Sort.Direction.DESC) Pageable pageable) {
        var filter = new TransactionSearch.Filter(direction, types, from, to, minAmount, maxAmount, accountNumbers);
        if (filter.isEmpty()) {
            return new PagedModel<>(categories.withCategories(accountService.listTransactions(id, pageable)));
        }
        accountService.get(id); // an unknown account is a 404, not an empty result
        return new PagedModel<>(categories.withCategories(transactionSearch.search(id, filter, pageable)));
    }

    /** Money in and out for each of the last months (12 unless months= says otherwise), oldest first. */
    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @GetMapping("/{id}/summary")
    public List<AccountStatements.MonthSummary> summary(@PathVariable Long id,
            @RequestParam(defaultValue = "12") int months) {
        return accountStatements.summary(id, months);
    }

    /** One month's statement as a PDF, this month unless month=YYYY-MM says otherwise. */
    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @GetMapping(value = "/{id}/statement", produces = StatementPdf.CONTENT_TYPE)
    public ResponseEntity<byte[]> statement(@PathVariable Long id, @RequestParam(required = false) YearMonth month) {
        AccountStatements.File file = accountStatements.forMonth(id, month);
        return asDownload(file.name(), file.content());
    }

    /** A whole year as a PDF: totals, interest earned and month by month. */
    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @GetMapping(value = "/{id}/statement/year", produces = StatementPdf.CONTENT_TYPE)
    public ResponseEntity<byte[]> yearEndStatement(@PathVariable Long id, @RequestParam int year) {
        AccountStatements.File file = accountStatements.forYear(id, year);
        return asDownload(file.name(), file.content());
    }

    /** The same month's entries as a CSV for spreadsheets, this month unless month=YYYY-MM says otherwise. */
    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @GetMapping(value = "/{id}/statement.csv", produces = StatementCsv.CONTENT_TYPE)
    public ResponseEntity<byte[]> statementCsv(@PathVariable Long id, @RequestParam(required = false) YearMonth month) {
        AccountStatements.File file = accountStatements.csvForMonth(id, month);
        return asDownload(file.name(), file.content(), new MediaType("text", "csv", StandardCharsets.UTF_8));
    }

    /** A receipt for one transfer, as a PDF. */
    @PreAuthorize("@access.canViewAccount(authentication, #id)")
    @GetMapping(value = "/{id}/transactions/{transactionId}/receipt", produces = StatementPdf.CONTENT_TYPE)
    public ResponseEntity<byte[]> receipt(@PathVariable Long id, @PathVariable Long transactionId) {
        AccountStatements.File file = accountStatements.receipt(id, transactionId);
        return asDownload(file.name(), file.content());
    }

    /** A PDF sent as an attachment, so the browser saves it under this name rather than showing it. */
    public static ResponseEntity<byte[]> asDownload(String name, byte[] content) {
        return asDownload(name, content, MediaType.APPLICATION_PDF);
    }

    /** Sent as an attachment, so the browser saves it under this name rather than showing it. */
    public static ResponseEntity<byte[]> asDownload(String name, byte[] content, MediaType type) {
        return ResponseEntity.ok()
                .contentType(type)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(content);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long id) {
        accountService.delete(id);
    }
}
