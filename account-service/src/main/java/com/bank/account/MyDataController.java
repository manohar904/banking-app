package com.bank.account;

import com.bank.common.data.PersonalDataExport;
import com.bank.common.security.Callers;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * "Download my data": this service's part, for the signed-in customer only. Accounts include joint accounts they hold.
 * Left out: other people's customer ids (the other holder of a joint account, the other side of a money request),
 * which member of staff did what, why a payment was flagged (that would teach how to avoid it), transfer codes, and
 * the bank's own bookkeeping (which months' summaries were sent).
 */
@RestController
@RequiredArgsConstructor
class MyDataController {

    /** The accounts the customer owns or holds jointly. Takes the customer id twice. */
    private static final String MY_ACCOUNTS =
            "(select id from accounts where customer_id = ? union select account_id from account_holders where customer_id = ?)";
    private static final String MY_CARDS = "(select id from cards where customer_id = ?)";

    private final JdbcTemplate jdbc;

    @GetMapping("/api/my-data")
    @Transactional(readOnly = true)
    public Map<String, List<Map<String, Object>>> myData(Authentication caller) {
        long c = Callers.customerIdOf(caller);
        return new PersonalDataExport(jdbc)
                .add("accounts", """
                        select id, account_number, type, currency, nickname, balance, set_aside, overdraft_limit,
                               case when customer_id = ? then 'owner' else 'joint holder' end as you_are,
                               created_at, updated_at, next_interest_on, dormant_since
                        from accounts where id in %s order by id""".formatted(MY_ACCOUNTS), c, c, c)
                .add("account-transactions", """
                        select id, account_id, type, amount, amount_inr, balance_after, counterparty_account_number, transfer_id,
                               original_amount, original_currency, exchange_rate, loan_id, card_id, biller_name, by_customer, created_at
                        from account_transactions where account_id in %s order by account_id, id"""
                        .formatted(MY_ACCOUNTS), c, c)
                .add("transaction-categories", """
                        select transaction_id, account_id, category, set_at
                        from transaction_categories where account_id in %s order by transaction_id"""
                        .formatted(MY_ACCOUNTS), c, c)
                .add("savings-goals", """
                        select account_id, name, target_amount, target_date, created_at, updated_at
                        from savings_goals where account_id in %s order by account_id""".formatted(MY_ACCOUNTS), c, c)
                .add("savings-pots", """
                        select id, account_id, name, amount, target_amount, created_at, updated_at
                        from savings_pots where account_id in %s order by id""".formatted(MY_ACCOUNTS), c, c)
                .add("nominees", """
                        select n.account_id, n.name, n.relationship, n.share_percent, n.set_at
                        from account_nominees n join accounts a on a.id = n.account_id
                        where a.customer_id = ? order by n.id""", c)
                .add("round-ups", """
                        select account_id, savings_account_id, round_to, created_at, updated_at
                        from round_ups where account_id in %s order by account_id""".formatted(MY_ACCOUNTS), c, c)
                .add("auto-sweeps", """
                        select account_id, savings_account_id, keep_amount, next_on, created_at, updated_at
                        from auto_sweeps where account_id in %s order by account_id""".formatted(MY_ACCOUNTS), c, c)
                .add("spending-alerts", """
                        select account_id, amount, created_at, updated_at
                        from spending_alerts where account_id in %s order by account_id""".formatted(MY_ACCOUNTS), c, c)
                .add("category-budgets", """
                        select account_id, category, amount, created_at, updated_at
                        from category_budgets where account_id in %s order by account_id, category"""
                        .formatted(MY_ACCOUNTS), c, c)
                .add("fixed-deposits", """
                        select id, account_id, principal, term_months, annual_rate, early_annual_rate, opened_on,
                               matures_on, status, interest_paid, closed_on, created_at
                        from fixed_deposits where account_id in %s order by id""".formatted(MY_ACCOUNTS), c, c)
                .add("recurring-deposits", """
                        select id, account_id, monthly_amount, term_months, annual_rate, early_annual_rate, opened_on,
                               matures_on, status, interest_paid, closed_on, created_at
                        from recurring_deposits where account_id in %s order by id""".formatted(MY_ACCOUNTS), c, c)
                .add("recurring-deposit-payments", """
                        select deposit_id, number, amount, paid_on
                        from recurring_deposit_payments
                        where deposit_id in (select id from recurring_deposits where account_id in %s)
                        order by deposit_id, number""".formatted(MY_ACCOUNTS), c, c)
                .add("overdraft-interest", """
                        select account_id, month, amount, charged_at
                        from overdraft_interest_months where account_id in %s order by account_id, month"""
                        .formatted(MY_ACCOUNTS), c, c)
                .add("cards", """
                        select id, last_four, expires_on, status, credit_limit, owed, cashback_account_id,
                               next_statement_on, created_at, closed_at
                        from cards where customer_id = ? order by id""", c)
                .add("card-transactions", """
                        select id, card_id, type, amount, owed_after, merchant, account_id, created_at
                        from card_transactions where card_id in %s order by card_id, id""".formatted(MY_CARDS), c)
                .add("card-statements", """
                        select id, card_id, period_start, period_end, interest, balance, minimum_payment, due_on, created_at
                        from card_statements where card_id in %s order by card_id, id""".formatted(MY_CARDS), c)
                .add("card-replacements", """
                        select card_id, old_last_four, new_last_four, reason, replaced_at
                        from card_replacements where card_id in %s order by replaced_at""".formatted(MY_CARDS), c)
                .add("card-cashback", """
                        select card_id, card_transaction_id, amount, earned_at, payout_id
                        from card_cashback where card_id in %s order by id""".formatted(MY_CARDS), c)
                .add("card-cashback-payouts", """
                        select id, card_id, account_id, amount, paid_at
                        from card_cashback_payouts where card_id in %s order by id""".formatted(MY_CARDS), c)
                .add("loans", """
                        select id, account_id, status, principal, annual_rate, term_months, monthly_payment,
                               remaining_principal, payments_made, purpose, decision_note, next_payment_due,
                               requested_at, decided_at, closed_at
                        from loans where customer_id = ? order by id""", c)
                .add("loan-repayments", """
                        select loan_id, amount, interest, principal, remaining_after, created_at
                        from loan_repayments where loan_id in (select id from loans where customer_id = ?)
                        order by loan_id, id""", c)
                .add("payees", """
                        select id, name, account_number, created_at
                        from payees where customer_id = ? order by id""", c)
                .add("scheduled-payments", """
                        select id, from_account_id, to_account_number, amount, day_of_month, reference, status,
                               next_payment_on, last_sent_on, problem, created_at, cancelled_at
                        from scheduled_payments where customer_id = ? order by id""", c)
                .add("bill-payments", """
                        select p.id, p.account_id, b.name as biller, p.reference, p.amount, p.paid_at
                        from bill_payments p join billers b on b.id = p.biller_id
                        where p.customer_id = ? order by p.id""", c)
                .add("money-requests", """
                        select id,
                               case when requester_customer_id = ? then 'you asked' else 'you were asked' end as direction,
                               amount, note, status, created_at, expires_at, answered_at, split_id,
                               case when requester_customer_id = ? then payer_address end as you_asked
                        from money_requests where requester_customer_id = ? or payer_customer_id = ? order by id""",
                        c, c, c, c)
                .add("disputes", """
                        select id, card_transaction_id, account_transaction_id, amount, reason, details, answer, status,
                               created_at, resolved_at
                        from disputes where customer_id = ? order by id""", c)
                .add("flagged-payments", """
                        select id, transaction_id, account_id, to_account_number, amount, status, created_at, reviewed_at
                        from payment_flags where customer_id = ? order by id""", c)
                .add("transfer-limit", """
                        select own_limit, parent_limit, staff_limit, today_limit, today_on, updated_at
                        from customer_transfer_limits where customer_id = ?""", c)
                .add("payment-address", """
                        select handle || '@bank' as address, account_id, created_at, updated_at
                        from payment_addresses where customer_id = ?""", c)
                .add("children", """
                        select child_customer_id, created_at, pocket_money_amount, pocket_money_day,
                               pocket_money_from_account_id, pocket_money_to_account_id, pocket_money_next_on,
                               pocket_money_problem
                        from children where parent_customer_id = ? order by created_at""", c)
                .parts();
    }
}
