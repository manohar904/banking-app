package com.bank.account.card;

import com.bank.account.AccountController;
import com.bank.account.AccountStatements;
import com.bank.account.approval.Approvals;
import com.bank.account.card.CardDtos.CardResponse;
import com.bank.account.statement.StatementPdf;
import com.bank.account.card.CardDtos.CardStatementResponse;
import com.bank.account.card.CardDtos.CardTransactionResponse;
import com.bank.account.card.CardDtos.IssueCard;
import com.bank.account.card.CardDtos.NewLimit;
import com.bank.account.card.CardDtos.Payment;
import com.bank.account.card.CardDtos.Purchase;
import com.bank.account.card.CardDtos.SetControls;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.data.web.PagedModel;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Credit cards. Who may call what is in SecurityConfig; CardService keeps customers to their own cards. */
@RestController
@RequestMapping("/api/cards")
@RequiredArgsConstructor
public class CardController {

    private final CardService cards;
    private final CardCashback cashback;
    private final Approvals approvals;

    /** Staff only. A large limit waits for a second member of staff (202 with the request); see Approvals. */
    @PostMapping
    public ResponseEntity<?> issue(@Valid @RequestBody IssueCard request, Authentication caller) {
        if (approvals.neededForCardLimit(request.creditLimit())) {
            return approvals.ask(caller, Approvals.Kind.CARD_ISSUE, request.customerId(),
                    Map.of("customerId", request.customerId(), "creditLimit", request.creditLimit()),
                    "New credit card for customer " + request.customerId() + " with a limit of "
                            + request.creditLimit().toPlainString() + " INR");
        }
        CardResponse created = cards.issue(request.customerId(), request.creditLimit());
        return ResponseEntity.created(URI.create("/api/cards/" + created.id())).body(created);
    }

    /** A customer gets their own; staff say whose with customerId=. */
    @GetMapping
    public List<CardResponse> list(Authentication caller, @RequestParam(required = false) Long customerId) {
        return cards.list(caller, customerId);
    }

    @GetMapping("/{id}")
    public CardResponse get(Authentication caller, @PathVariable Long id) {
        return cards.get(caller, id);
    }

    /** Newest first. */
    @GetMapping("/{id}/transactions")
    public PagedModel<CardTransactionResponse> transactions(Authentication caller, @PathVariable Long id,
            @PageableDefault(sort = "id", direction = Sort.Direction.DESC) Pageable pageable) {
        return new PagedModel<>(cards.transactions(caller, id, pageable));
    }

    /** Newest first. */
    @GetMapping("/{id}/statements")
    public PagedModel<CardStatementResponse> statements(Authentication caller, @PathVariable Long id,
            @PageableDefault(size = 12, sort = "id", direction = Sort.Direction.DESC) Pageable pageable) {
        return new PagedModel<>(cards.statements(caller, id, pageable));
    }

    /** Staff only. */
    @PostMapping("/{id}/purchases")
    public CardResponse purchase(@PathVariable Long id, @Valid @RequestBody Purchase purchase) {
        return cards.purchase(id, purchase.amount(), purchase.merchant(),
                purchase.channel() == null ? CardControls.Channel.IN_STORE : purchase.channel(),
                Boolean.TRUE.equals(purchase.international()));
    }

    /** The card's spending controls, with what it has spent this month. */
    @GetMapping("/{id}/controls")
    public CardControls.Controls controls(Authentication caller, @PathVariable Long id) {
        return cards.controls(caller, id);
    }

    /** The customer for their own card, or staff. */
    @PutMapping("/{id}/controls")
    public CardControls.Controls setControls(Authentication caller, @PathVariable Long id,
            @Valid @RequestBody SetControls request) {
        return cards.setControls(caller, id, request.online(), request.international(), request.contactless(),
                request.monthlyCap());
    }

    /** One statement as a PDF, to save. */
    @GetMapping(value = "/{id}/statements/{statementId}/pdf", produces = StatementPdf.CONTENT_TYPE)
    public ResponseEntity<byte[]> statementPdf(Authentication caller, @PathVariable Long id,
            @PathVariable Long statementId) {
        AccountStatements.File file = cards.statementPdf(caller, id, statementId);
        return AccountController.asDownload(file.name(), file.content());
    }

    @PostMapping("/{id}/payments")
    public CardResponse pay(Authentication caller, @PathVariable Long id, @Valid @RequestBody Payment payment) {
        return cards.pay(caller, id, payment.fromAccountId(), payment.amount());
    }

    @PostMapping("/{id}/freeze")
    public CardResponse freeze(Authentication caller, @PathVariable Long id) {
        return cards.freeze(caller, id);
    }

    /** Every active card at once. A customer freezes their own; staff say whose with customerId=. */
    @PostMapping("/freeze-all")
    public List<CardResponse> freezeAll(Authentication caller, @RequestParam(required = false) Long customerId) {
        return cards.freezeAll(caller, customerId);
    }

    @PostMapping("/{id}/unfreeze")
    public CardResponse unfreeze(Authentication caller, @PathVariable Long id) {
        return cards.unfreeze(caller, id);
    }

    /** A new number and expiry date for a card reported lost, stolen or damaged. Customers and staff. */
    @PostMapping("/{id}/replace")
    public CardResponse replace(Authentication caller, @PathVariable Long id,
            @Valid @RequestBody CardDtos.ReplaceCard request) {
        return cards.replace(caller, id, request.reason());
    }

    /** The numbers the card used to have, newest first. */
    @GetMapping("/{id}/replacements")
    public List<CardDtos.ReplacementResponse> replacements(Authentication caller, @PathVariable Long id) {
        return cards.replacements(caller, id);
    }

    /** What the card has earned in cashback, and where and when it is paid. */
    @GetMapping("/{id}/cashback")
    public CardCashback.View cashback(Authentication caller, @PathVariable Long id) {
        return cashback.view(caller, id);
    }

    /** Picks the account cashback is paid into. Customers and staff. */
    @PutMapping("/{id}/cashback")
    public CardCashback.View payCashbackInto(Authentication caller, @PathVariable Long id,
            @Valid @RequestBody CardCashback.PayInto request) {
        return cashback.payInto(caller, id, request.accountId());
    }

    /** Staff only. Raising it to a large limit waits for a second member of staff; see Approvals. */
    @PutMapping("/{id}/limit")
    public ResponseEntity<?> changeLimit(@PathVariable Long id, @Valid @RequestBody NewLimit limit, Authentication caller) {
        CardResponse card = cards.get(caller, id);
        if (approvals.neededForCardLimit(limit.creditLimit())
                && approvals.neededForRaise(card.creditLimit(), limit.creditLimit())) {
            return approvals.ask(caller, Approvals.Kind.CARD_LIMIT, card.customerId(),
                    Map.of("cardId", id, "creditLimit", limit.creditLimit()), "Credit limit of card ending "
                            + card.lastFour() + " raised to " + limit.creditLimit().toPlainString() + " INR");
        }
        return ResponseEntity.ok(cards.changeLimit(id, limit.creditLimit()));
    }

    /** Staff only. */
    @PostMapping("/{id}/close")
    public CardResponse close(@PathVariable Long id) {
        return cards.close(id);
    }
}
