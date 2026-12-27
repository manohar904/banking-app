package com.bank.customer;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What to tell a customer about an event, in words. Shared by transaction emails and in-app
 * notifications, so both always say the same thing.
 */
final class TransactionMessages {

    /** One thing to tell one customer. The title is a full sentence without the final full stop. */
    record Message(String eventId, String type, long customerId, String title, String detail) {
    }

    /** Published by account-service when a transfer the customer sent looks unusual. May not be them, so always sent. */
    static final String PAYMENT_FLAGGED = "PAYMENT_FLAGGED";

    /**
     * Published by account-service when a customer reports a payment, and when staff decide on it. Always sent: the
     * customer is waiting for the answer, and a report they did not make means someone else is in the account.
     */
    static final Set<String> DISPUTE = Set.of("DISPUTE_OPENED", "DISPUTE_RESOLVED");

    /** Published by account-service on the first of each month: last month in short, for each customer. */
    static final String MONTHLY_SUMMARY = "MONTHLY_SUMMARY";

    /**
     * Published by account-service when a customer's daily transfer limit is changed, by staff or by the customer.
     * Always sent: a higher limit the customer did not ask for may be someone else getting ready to empty the account.
     */
    static final String TRANSFER_LIMIT = "TRANSFER_LIMIT_CHANGED";

    /**
     * Published by Help when someone writes. The customer is told when the bank writes to them, always: they may be
     * waiting for the answer. Neither the event nor the message says what was written; it is only shown in the app.
     */
    static final Set<String> HELP = Set.of("HELP_REQUEST_OPENED", "HELP_MESSAGE_SENT");

    /**
     * Published by customer-service when a customer downloads a copy of their data. Always sent: if someone else
     * signed in as them, this is how they find out.
     */
    static final String DATA_DOWNLOADED = "PERSONAL_DATA_DOWNLOADED";

    /** Published by account-service when a card's own controls refused a purchase. Always sent: it may be fraud. */
    static final String CARD_BLOCKED = "CARD_PURCHASE_BLOCKED";

    /**
     * Published by account-service for children's accounts. Always sent: a child is told when a parent can see their
     * accounts, or no longer can, and a parent when pocket money could not be paid. Pocket money paid is a normal
     * message, like a transfer.
     */
    static final Set<String> CHILDREN_ALWAYS = Set.of("CHILD_LINKED", "CHILD_UNLINKED", "POCKET_MONEY_MISSED");
    static final String POCKET_MONEY_PAID = "POCKET_MONEY_PAID";

    /** Published by account-service when a category budget is 80% used or passed. Asked for, so always sent. */
    static final Set<String> BUDGET = Set.of("BUDGET_NEARLY_USED", "BUDGET_PASSED");

    /** How categories read in messages; account-service sends the names. */
    private static final Map<String, String> CATEGORY_NAMES = Map.ofEntries(
            Map.entry("GROCERIES", "Groceries"), Map.entry("BILLS", "Bills"), Map.entry("TRANSPORT", "Transport"),
            Map.entry("EATING_OUT", "Eating out"), Map.entry("SHOPPING", "Shopping"),
            Map.entry("ENTERTAINMENT", "Entertainment"), Map.entry("HEALTH", "Health"), Map.entry("HOME", "Home"),
            Map.entry("TRAVEL", "Travel"), Map.entry("CASH", "Cash"), Map.entry("SAVINGS", "Savings"),
            Map.entry("LOANS_AND_CARDS", "Loans and cards"), Map.entry("GIFTS", "Gifts"), Map.entry("OTHER", "Other"));

    /** Published by auth-service when someone signs in from a browser it has not seen them use. */
    static final String NEW_DEVICE = "NEW_DEVICE_SIGNED_IN";

    /** Published by account-service when cards are frozen or unfrozen. Not about money, like NEW_DEVICE. */
    static final Set<String> CARD_SECURITY = Set.of("CARD_FROZEN", "CARD_UNFROZEN", "ALL_CARDS_FROZEN", "CARD_REPLACED");

    /** Published by account-service when an unused account can't be paid from any more, or can again. Always sent. */
    static final Set<String> DORMANCY = Set.of("ACCOUNT_DORMANT", "ACCOUNT_REACTIVATED");

    /** Published by account-service when an account's nominees change. Always sent: it may be someone else in the account. */
    static final String NOMINEES = "NOMINEES_CHANGED";

    /** Exact decimals: as a double, a large amount would show the wrong cents. */
    private static final JsonMapper JSON =
            JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    private TransactionMessages() {
    }

    /** The event as JSON, or null if it can't be read. */
    static JsonNode parse(String payload) {
        try {
            return JSON.readTree(payload);
        } catch (JacksonException e) {
            return null;
        }
    }

    /** The message for this event, or null when it is not one a customer is told about. */
    static Message of(JsonNode event) {
        String type = event.path("type").asString("");
        JsonNode data = event.path("data");
        if (type.equals(NEW_DEVICE)) {
            return newDevice(event, data);
        }
        if (CARD_SECURITY.contains(type)) {
            return cardSecurity(event, type, data);
        }
        if (type.equals(NOMINEES)) {
            return nominees(event, data);
        }
        if (DORMANCY.contains(type)) {
            return dormancy(event, type, data);
        }
        if (type.equals(PAYMENT_FLAGGED)) {
            return paymentFlagged(event, data);
        }
        if (BUDGET.contains(type)) {
            return budget(event, type, data);
        }
        if (DISPUTE.contains(type)) {
            return dispute(event, type, data);
        }
        if (type.equals(MONTHLY_SUMMARY)) {
            return monthlySummary(event, data);
        }
        if (type.equals("OVERDRAFT_LIMIT_SET")) {
            return overdraftLimit(event, data);
        }
        if (type.equals(TRANSFER_LIMIT)) {
            return transferLimit(event, data);
        }
        if (HELP.contains(type)) {
            return fromTheBank(event, type, data);
        }
        if (type.equals(DATA_DOWNLOADED)) {
            return dataDownloaded(event, data);
        }
        if (type.equals(CARD_BLOCKED)) {
            return cardBlocked(event, data);
        }
        if (CHILDREN_ALWAYS.contains(type) || type.equals(POCKET_MONEY_PAID)) {
            return children(event, type, data);
        }
        if (type.equals("MONEY_REQUESTED") || type.equals("MONEY_REQUEST_DECLINED")) {
            return moneyRequest(event, type, data);
        }
        String headline = headline(type);
        if (headline == null || !data.has("customerId") || !data.has("accountEnding")
                || !data.path("amount").isNumber()) {
            return null; // Events from before these fields existed have no one to tell.
        }
        if (data.path("amount").decimalValue().signum() == 0) {
            return null; // A statement with nothing owed needs no message.
        }
        String title = headline.formatted(inCurrency(money(data.path("amount")), data), data.path("accountEnding").asString());
        return new Message(event.path("eventId").asString(), type, data.path("customerId").asLong(), title,
                conversion(data) + afterwards(data));
    }

    /**
     * A sign-in from a browser this person had not used before. Not about money, so it has its own
     * wording. Only the kind of network is in the event, never the address.
     */
    private static Message newDevice(JsonNode event, JsonNode data) {
        if (!data.has("customerId")) {
            return null;
        }
        String browser = data.path("browser").asString("an unknown browser");
        String network = data.path("network").asString("Unknown network");
        return new Message(event.path("eventId").asString(), NEW_DEVICE, data.path("customerId").asLong(),
                "New sign-in to your account from " + browser,
                "Network: " + network + "\n"
                        + "If this was you, there is nothing to do.\n"
                        + "If it was not, change your password now, then open Devices in the app and sign that"
                        + " device out.\n");
    }

    /**
     * A card frozen, unfrozen or replaced, one at a time or frozen all together. Freezing all cards also publishes a
     * CARD_FROZEN per card, marked "together", which says nothing: the customer hears once.
     */
    private static Message cardSecurity(JsonNode event, String type, JsonNode data) {
        if (!data.has("customerId") || data.path("together").asBoolean(false)) {
            return null;
        }
        String byStaff = "STAFF".equals(event.path("actorRole").asString(""))
                ? "This was done by bank staff.\n" : "";
        String title;
        String detail;
        if (type.equals("ALL_CARDS_FROZEN")) {
            List<String> endings = new ArrayList<>();
            data.path("cardEndings").forEach(ending -> endings.add(ending.asString()));
            if (endings.isEmpty()) {
                return null;
            }
            title = endings.size() == 1 ? "Your card ending " + endings.getFirst() + " was frozen"
                    : "All your cards were frozen (ending " + String.join(", ", endings) + ")";
            detail = "Purchases on them are refused until you unfreeze them. You can still pay them.\n";
        } else if (type.equals("CARD_REPLACED")) {
            if (!data.has("oldCardEnding") || !data.has("cardEnding")) {
                return null;
            }
            String old = data.path("oldCardEnding").asString();
            String why = switch (data.path("reason").asString("")) {
                case "LOST" -> "reported lost";
                case "STOLEN" -> "reported stolen";
                case "DAMAGED" -> "reported damaged";
                default -> "replaced";
            };
            title = "Your card ending " + old + " was replaced by a new card ending " + data.path("cardEnding").asString();
            detail = "The card ending " + old + " was " + why + " and can never be used again.\n"
                    + "Your new card has the same limit, and what you owe and your statements moved to it.\n"
                    + "If you did not ask for this, contact the bank through Help straight away and change your"
                    + " password.\n";
        } else if (data.has("cardEnding")) {
            String ending = data.path("cardEnding").asString();
            if (type.equals("CARD_FROZEN")) {
                title = "Your card ending " + ending + " was frozen";
                detail = "Purchases on it are refused until it is unfrozen. You can still pay it.\n";
            } else {
                title = "Your card ending " + ending + " was unfrozen";
                detail = "It can be used for purchases again.\n"
                        + "If you did not unfreeze it, freeze it again in the app straight away and change your"
                        + " password.\n";
            }
        } else {
            return null; // From before events said which card.
        }
        return new Message(event.path("eventId").asString(), type, data.path("customerId").asLong(), title,
                detail + byStaff);
    }

    /**
     * One customer asking another for money: the person asked is told, and the asker is told if it is
     * declined. A paid request needs no message of its own: the transfer it makes already sends one.
     * Names stay out of events, so the message sends the person to the app to see who is asking.
     */
    private static Message moneyRequest(JsonNode event, String type, JsonNode data) {
        if (!data.has("customerId") || !data.path("amount").isNumber()) {
            return null;
        }
        String amount = money(data.path("amount"));
        boolean asked = type.equals("MONEY_REQUESTED");
        return new Message(event.path("eventId").asString(), type, data.path("customerId").asLong(),
                asked ? "You have been asked to pay " + amount : "Your request for " + amount + " was declined",
                asked ? "Open the app to see who is asking, then pay or decline it.\n"
                        + "Requests you don't answer expire after 30 days.\n"
                        : "No money was sent.\n");
    }

    /**
     * A transfer the customer sent that looked unusual. The bank's rules stay out of the wording, so it
     * does not teach anyone how to stay under them.
     */
    private static Message paymentFlagged(JsonNode event, JsonNode data) {
        if (!data.has("customerId") || !data.path("amount").isNumber()) {
            return null;
        }
        return new Message(event.path("eventId").asString(), PAYMENT_FLAGGED, data.path("customerId").asLong(),
                "Was this you? A transfer of " + money(data.path("amount")) + " from your account ending "
                        + data.path("accountEnding").asString(""),
                "This transfer looked unusual for your account, so we are checking it.\n"
                        + "If you made it, there is nothing to do.\n"
                        + "If you did not, change your password now, sign out other devices under Devices in the"
                        + " app, and tell us through Help straight away.\n");
    }

    /**
     * Last month in short, per account: money in, money out and the balance at the end. Sent like other
     * transaction emails, so only to customers who have them on; it is always in the app.
     */
    private static Message monthlySummary(JsonNode event, JsonNode data) {
        if (!data.has("customerId") || !data.has("month") || !data.path("accounts").isArray()) {
            return null;
        }
        String month;
        try {
            month = YearMonth.parse(data.path("month").asString())
                    .format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH));
        } catch (DateTimeParseException e) {
            return null;
        }
        StringBuilder detail = new StringBuilder();
        data.path("accounts").forEach(account -> {
            String type = account.path("type").asString("");
            String kind = type.isEmpty() ? "Account" : type.charAt(0) + type.substring(1).toLowerCase(Locale.ROOT);
            detail.append(kind).append(" account ending ").append(account.path("accountEnding").asString(""))
                    .append(": in ").append(inCurrency(money(account.path("moneyIn")), account))
                    .append(", out ").append(inCurrency(money(account.path("moneyOut")), account))
                    .append(", balance at the end of the month ")
                    .append(inCurrency(money(account.path("closingBalance")), account))
                    .append("\n");
        });
        if (detail.isEmpty()) {
            return null;
        }
        boolean foreign = false;
        for (JsonNode account : data.path("accounts")) {
            foreign |= !account.path("currency").asString("INR").equals("INR");
        }
        detail.append("In total: ").append(money(data.path("moneyIn"))).append(" in and ")
                .append(money(data.path("moneyOut"))).append(foreign ? " out, in INR.\n" : " out.\n")
                .append("Your statements for the month are on each account's page in the app.\n");
        return new Message(event.path("eventId").asString(), MONTHLY_SUMMARY, data.path("customerId").asLong(),
                "Your summary for " + month, detail.toString());
    }

    /** A payment the customer reported, or what the bank decided. The bank's answer stays out of events. */
    private static Message dispute(JsonNode event, String type, JsonNode data) {
        if (!data.has("customerId") || !data.path("amount").isNumber()) {
            return null;
        }
        String amount = money(data.path("amount"));
        String title;
        String detail;
        if (type.equals("DISPUTE_OPENED")) {
            title = "We are looking into the payment of " + amount + " you reported";
            detail = "We will tell you here and by email when we have decided. You can follow it in the app.\n"
                    + ("NOT_ME".equals(data.path("reason").asString(""))
                            ? "If someone else made this payment, freeze your cards and change your password now.\n" : "");
        } else if ("REFUNDED".equals(data.path("outcome").asString(""))) {
            title = "The payment of " + amount + " you reported was refunded";
            detail = "The money is back on your card or in your account. The details are in the app.\n";
        } else {
            title = "The payment of " + amount + " you reported was not refunded";
            detail = "Open the app to read why. If you disagree, contact us through Help.\n";
        }
        return new Message(event.path("eventId").asString(), type, data.path("customerId").asLong(), title, detail);
    }

    /** Staff gave a checking account an overdraft, changed it or took it away. */
    private static Message overdraftLimit(JsonNode event, JsonNode data) {
        if (!data.has("customerId") || !data.path("overdraftLimit").isNumber()) {
            return null;
        }
        String ending = data.path("accountEnding").asString("");
        boolean removed = data.path("overdraftLimit").decimalValue().signum() == 0;
        return new Message(event.path("eventId").asString(), "OVERDRAFT_LIMIT_SET", data.path("customerId").asLong(),
                removed ? "The overdraft on your account ending " + ending + " was removed"
                        : "Your account ending " + ending + " now has an overdraft of " + money(data.path("overdraftLimit")),
                removed ? "The balance can no longer go below zero.\n"
                        : "The balance can go down to minus this amount. Interest is charged monthly on each day's"
                                + " overdrawn balance; the rate is on the account's page.\n");
    }

    /** The customer's daily transfer limit was changed, by staff or by themselves. */
    private static Message transferLimit(JsonNode event, JsonNode data) {
        if (!data.has("customerId") || !data.path("dailyLimit").isNumber() || !data.path("usualLimit").isNumber()) {
            return null;
        }
        String limit = money(data.path("dailyLimit"));
        String usual = money(data.path("usualLimit"));
        String title = switch (data.path("change").asString("")) {
            case "TODAY_ONLY" -> "Your daily transfer limit is " + limit + " for today";
            case "OWN_LIMIT" -> "You lowered your daily transfer limit to " + limit;
            case "PARENT_LIMIT" -> "Your parent or guardian set your daily transfer limit to " + limit;
            case "BANK_LIMIT", "OWN_LIMIT_REMOVED", "PARENT_LIMIT_REMOVED" -> "Your daily transfer limit is back to " + limit;
            default -> "Your daily transfer limit is now " + limit;
        };
        String change = data.path("change").asString("");
        boolean byStaff = "STAFF".equals(event.path("actorRole").asString(""));
        String who = byStaff ? "This was changed by bank staff.\n"
                : change.startsWith("PARENT_LIMIT") ? "Your parent or guardian changed this in the app.\n"
                : "You changed this in the app.\n";
        String tomorrow = "TODAY_ONLY".equals(data.path("change").asString(""))
                ? "From tomorrow it is " + usual + " again.\n" : "";
        return new Message(event.path("eventId").asString(), TRANSFER_LIMIT, data.path("customerId").asLong(), title,
                "This is the most you can send by transfer yourself in one day.\n" + tomorrow + who);
    }

    /** The bank wrote to the customer: a reply, or a new conversation. Nothing for what the customer writes. */
    private static Message fromTheBank(JsonNode event, String type, JsonNode data) {
        if (!data.path("fromBank").asBoolean(false) || !data.has("customerId")) {
            return null;
        }
        return new Message(event.path("eventId").asString(), type, data.path("customerId").asLong(),
                type.equals("HELP_MESSAGE_SENT") ? "The bank replied to your message" : "You have a new message from the bank",
                "Open Help in the app to read it. For your safety, we never put the message itself in an email.\n");
    }

    /** Children's accounts: to the child when linked, unlinked or paid; to the parent when pocket money was missed. */
    private static Message children(JsonNode event, String type, JsonNode data) {
        if (!data.has("customerId")) {
            return null;
        }
        String id = event.path("eventId").asString();
        long to = data.path("customerId").asLong();
        return switch (type) {
            case "CHILD_LINKED" -> new Message(id, type, to, "Your parent or guardian can now see your accounts",
                    "They can see your accounts and what goes in and out, pay you pocket money and set the most you can"
                            + " send in a day. They can't move your money.\n");
            case "CHILD_UNLINKED" -> new Message(id, type, to, "Your accounts are no longer linked to a parent",
                    "Your parent or guardian can no longer see your accounts, and pocket money has stopped.\n");
            case "POCKET_MONEY_PAID" -> data.path("amount").isNumber()
                    ? new Message(id, type, to, "You got your pocket money: " + money(data.path("amount")),
                            "It was paid into your account by your parent or guardian.\n")
                    : null;
            case "POCKET_MONEY_MISSED" -> data.path("amount").isNumber()
                    ? new Message(id, type, to, "Pocket money of " + money(data.path("amount")) + " was not paid",
                            data.path("problem").asString("") + "\nIt will be paid next week if it can be. You can change"
                                    + " the account it comes from in the app.\n")
                    : null;
            default -> null;
        };
    }

    /** Says that they changed, not who they are: names stay out of events. */
    private static Message nominees(JsonNode event, JsonNode data) {
        if (!data.has("customerId")) {
            return null;
        }
        int count = data.path("nominees").asInt();
        String account = "your account ending " + data.path("accountEnding").asString("");
        return new Message(event.path("eventId").asString(), NOMINEES, data.path("customerId").asLong(),
                count == 0 ? "The nominees of " + account + " were removed" : "The nominees of " + account + " were changed",
                (count == 0 ? "It has no nominees now.\n" : "It has " + count + (count == 1 ? " nominee" : " nominees")
                        + " now. You can see them on the account's page.\n")
                        + "If this was not you, change your password now.\n");
    }

    /** An account not used for a long time was locked, or unlocked again. */
    private static Message dormancy(JsonNode event, String type, JsonNode data) {
        if (!data.has("customerId")) {
            return null;
        }
        String account = "Your account ending " + data.path("accountEnding").asString("");
        boolean dormant = type.equals("ACCOUNT_DORMANT");
        return new Message(event.path("eventId").asString(), type, data.path("customerId").asLong(),
                account + (dormant ? " is now dormant" : " can be used again"),
                dormant ? "It was not used for " + data.path("months").asInt() + " months. Your money is safe and can still"
                        + " come in, but none can go out until the bank reactivates the account.\n"
                        + "To use it again, write to us under Help in the app.\n"
                        : "The bank reactivated it, so money can be taken out again.\n");
    }

    /** A purchase the card's controls stopped, and why. */
    private static Message cardBlocked(JsonNode event, JsonNode data) {
        if (!data.has("customerId") || !data.path("amount").isNumber()) {
            return null;
        }
        return new Message(event.path("eventId").asString(), CARD_BLOCKED, data.path("customerId").asLong(),
                "A purchase of " + money(data.path("amount")) + " on your card ending "
                        + data.path("accountEnding").asString("") + " was refused",
                data.path("reason").asString("Your card's controls stopped it.") + "\n"
                        + "If this was you, you can change the card's controls in the app.\n"
                        + "If it was not, freeze the card in the app now.\n");
    }

    /** A copy of everything the bank holds about the customer was downloaded. */
    private static Message dataDownloaded(JsonNode event, JsonNode data) {
        if (!data.has("customerId")) {
            return null;
        }
        return new Message(event.path("eventId").asString(), DATA_DOWNLOADED, data.path("customerId").asLong(),
                "A copy of your data was downloaded",
                "Someone signed in to your account downloaded a copy of everything we hold about you.\n"
                        + "If this was you, there is nothing to do.\n"
                        + "If it was not, change your password now, then open Devices in the app and sign other devices"
                        + " out.\n");
    }

    /** A category budget nearly used up, or passed, this month. */
    private static Message budget(JsonNode event, String type, JsonNode data) {
        if (!data.has("customerId") || !data.path("amount").isNumber() || !data.path("budget").isNumber()) {
            return null;
        }
        String category = CATEGORY_NAMES.getOrDefault(data.path("category").asString(""), "a category");
        String ending = data.path("accountEnding").asString("");
        String title = type.equals("BUDGET_PASSED")
                ? "You are over your " + category + " budget on your account ending " + ending
                : "You have used most of your " + category + " budget on your account ending " + ending;
        return new Message(event.path("eventId").asString(), type, data.path("customerId").asLong(), title,
                "Spent on " + category + " this month: " + money(data.path("amount")) + " of "
                        + money(data.path("budget")) + ".\n"
                        + "Payments still go through as normal. You can change the budget on the account's page.\n");
    }

    private static String headline(String eventType) {
        return switch (eventType) {
            case "MONEY_DEPOSITED" -> "Deposit of %s to your account ending %s";
            case "MONEY_WITHDRAWN" -> "Withdrawal of %s from your account ending %s";
            case "INTEREST_PAID" -> "Interest of %s paid into your account ending %s";
            case "OVERDRAFT_INTEREST_CHARGED" -> "Overdraft interest of %s taken from your account ending %s";
            case "CASHBACK_PAID" -> "Card cashback of %s paid into your account ending %s";
            case "FIXED_DEPOSIT_OPENED" -> "Fixed deposit of %s opened from your account ending %s";
            case "FIXED_DEPOSIT_PAID_OUT" -> "Fixed deposit paid out: %s into your account ending %s";
            case "RECURRING_DEPOSIT_OPENED" -> "Recurring deposit opened: %s saved from your account ending %s";
            case "RECURRING_DEPOSIT_PAYMENT" -> "Recurring deposit payment of %s from your account ending %s";
            case "RECURRING_DEPOSIT_NOT_TAKEN" ->
                    "Recurring deposit payment of %s could not be taken from your account ending %s";
            case "RECURRING_DEPOSIT_PAID_OUT" -> "Recurring deposit paid out: %s into your account ending %s";
            case "AUTO_SWEEP_MOVED" -> "Auto-sweep moved %s to savings from your account ending %s";
            case "BILL_PAID" -> "Bill payment of %s from your account ending %s";
            case "TRANSFER_SENT" -> "Transfer of %s from your account ending %s";
            case "TRANSFER_RECEIVED" -> "Transfer of %s to your account ending %s";
            case "LOAN_PAID_OUT" -> "Loan of %s paid into your account ending %s";
            case "LOAN_REPAYMENT_TAKEN" -> "Loan repayment of %s from your account ending %s";
            case "LOAN_PAYMENT_NOT_TAKEN" -> "Loan payment of %s could not be taken from your account ending %s";
            case "CARD_PURCHASE" -> "Card purchase of %s on your card ending %s";
            case "CARD_PAYMENT_TAKEN" -> "Card payment of %s from your account ending %s";
            case "CARD_STATEMENT" -> "Your statement: %s owed on your card ending %s";
            case "CARD_LIMIT_NEARLY_REACHED" -> "You now owe %s on your card ending %s, close to its limit";
            case "SCHEDULED_PAYMENT_NOT_SENT" -> "Scheduled payment of %s could not be sent from your account ending %s";
            case "SPENDING_ALERT_PASSED" -> "You have spent %s this month from your account ending %s";
            default -> null;
        };
    }

    /**
     * Where things stand now: an account's new balance, or for a card purchase what is owed on the card.
     * An event with neither still gets its message, just without this part. Each line ends in a newline.
     */
    /** An amount with its currency, when that is not INR (amounts from before currencies were added have none). */
    private static String inCurrency(String amount, JsonNode data) {
        String currency = data.path("currency").asString("INR");
        return currency.equals("INR") ? amount : amount + " " + currency;
    }

    /** For money that arrived from an account in another currency: what was sent. */
    private static String conversion(JsonNode data) {
        if (!data.path("originalAmount").isNumber() || !data.has("originalCurrency")) {
            return "";
        }
        return "Sent as " + money(data.path("originalAmount")) + " " + data.path("originalCurrency").asString()
                + ", converted at the bank's rate.\n";
    }

    private static String afterwards(JsonNode data) {
        if (data.path("minimumPayment").isNumber() && data.has("dueOn")) {
            String interest = data.path("interest").isNumber() && data.path("interest").decimalValue().signum() > 0
                    ? "Interest added: " + money(data.path("interest")) + "\n" : "";
            return interest + "Minimum payment: " + money(data.path("minimumPayment")) + ", due by "
                    + data.path("dueOn").asString() + "\nPay it all by then and no interest is added.\n";
        }
        if (data.path("alertAmount").isNumber()) {
            return "That is more than the " + money(data.path("alertAmount"))
                    + " you asked to be told about. Payments still go through as normal.\n"
                    + "You can change or remove this alert on the account's page.\n";
        }
        if (data.has("lastTry")) {
            return data.path("missed").asBoolean(false)
                    ? "There was not enough money, so this month was missed. The deposit carries on next month.\n"
                    : "There was not enough money in the account. We try again every hour until the end of "
                            + data.path("lastTry").asString() + "; after that this month is missed and the deposit"
                            + " carries on next month.\n";
        }
        if (data.path("creditLimit").isNumber()) {
            return "The card's limit is " + money(data.path("creditLimit"))
                    + ". Purchases that would go over it are refused.\n";
        }
        if (data.path("balanceAfter").isNumber()) {
            if (data.has("biller")) {
                return "Paid to: " + data.path("biller").asString() + "\n"
                        + "New balance: " + money(data.path("balanceAfter")) + "\n";
            }
            String fixedDeposit = "";
            if (data.has("maturesOn") && data.path("months").isNumber()) {
                fixedDeposit = "The same is saved every month for " + data.path("months").asInt()
                        + " months, and all of it is paid back with its interest on "
                        + data.path("maturesOn").asString() + ".\n";
            } else if (data.has("maturesOn")) {
                fixedDeposit = "It is paid back with its interest on " + data.path("maturesOn").asString() + ".\n";
            } else if (data.path("principal").isNumber() && data.path("interest").isNumber()) {
                fixedDeposit = "You put in " + money(data.path("principal")) + " and earned "
                        + money(data.path("interest")) + " in interest"
                        + (data.path("early").asBoolean(false) ? ", at the lower rate for closing it early" : "") + ".\n";
            }
            return fixedDeposit + "New balance: " + inCurrency(money(data.path("balanceAfter")), data) + "\n";
        }
        if (data.path("owedAfter").isNumber()) {
            return "Now owed on the card: " + money(data.path("owedAfter")) + "\n";
        }
        return "";
    }

    private static String money(JsonNode amount) {
        BigDecimal exact = amount.decimalValue().setScale(2, RoundingMode.UNNECESSARY);
        return String.format(Locale.ROOT, "%,.2f", exact);
    }
}
