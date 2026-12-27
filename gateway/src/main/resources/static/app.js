"use strict";

const CUSTOMER_PAGE_SIZE = 20;
const TRANSACTION_PAGE_SIZE = 10;
const AUDIT_PAGE_SIZE = 25;
const HELP_PAGE_SIZE = 20;
const AUDIT_SOURCES = { accounts: "Accounts, money, loans and cards", customers: "Customers and help", auth: "Sign-ins and passwords" };
// Matches the API: at most 17 whole digits and 2 decimals.
const AMOUNT_PATTERN = /^\d{1,17}(\.\d{1,2})?$/;
/** A payment name such as ramu@bank (pay by name), typed instead of an account number. */
const PAYMENT_NAME = /^[a-z][a-z0-9.]{2,19}@bank$/i;

const state = {};

/** Also run at sign-in and sign-out, so one user's data is never left for the next. */
function resetState() {
  Object.assign(state, {
    user: null,
    customers: { content: [], page: null },
    customerPage: 0,
    customer: null,
    accounts: [],
    account: null,
    allowance: null,
    summary: null,
    transactions: { content: [], page: null },
    transactionPage: 0,
    // { accountId, open, values, query, error }: the search on the account page, kept while that account is open.
    transactionSearch: null,
    detailError: null,
    audit: null,
    findAccount: false,
    help: null,
    loans: [],
    scheduled: [],
    moneyRequests: { received: [], sent: [] },
    disputes: [],
    disputeBoard: null,
    payees: [],
    loan: null,
    cards: [],
    card: null,
    cardTransactions: { content: [], page: null },
    cardStatements: [],
    loanBoard: null,
    flagBoard: null,
  });
}

resetState();

const isStaff = () => state.user?.role === "STAFF";
const STAFF_ROLES = {
  MANAGER: ["Manager", "Can do everything."],
  TELLER: ["Teller", "Daily work with customers. Decisions such as loans, limits and rates need a manager."],
  AUDITOR: ["Auditor", "Sees everything and changes nothing."],
};
/** Without a staff role (signed in since before there were roles) only reading works, as for an auditor. */
const staffRoleName = (role) => STAFF_ROLES[role]?.[0] ?? "Read only";

// Bumped on every navigation, so a slow response for an old selection is ignored.
let selectionVersion = 0;

const $ = (id) => document.getElementById(id);

class ApiError extends Error {
  /** data is the whole answer, for the few errors that carry more than a message. */
  constructor(message, status, fieldErrors, data = null) {
    super(message);
    this.status = status;
    this.fieldErrors = fieldErrors ?? {};
    this.data = data;
  }
}

const MONEY_FIELDS = new Set(["balance", "amount", "balanceAfter", "dailyLimit", "sentToday", "remainingToday",
  "principal", "monthlyPayment", "remainingPrincipal", "nextPaymentAmount", "totalRepayable", "totalInterest",
  "interest", "remainingAfter", "minAmount", "maxAmount", "creditLimit", "owed", "available", "owedAfter",
  "targetAmount", "remaining", "perMonth", "typicalAmount", "lowestAmount", "highestAmount", "setAside", "overdraftLimit",
  "savingsInterestPaid", "overdraftInterest", "loanInterest", "cardInterest", "earned", "net", "waiting", "paidTotal",
  "interestIfClosedNow", "usualLimit", "bankLimit", "staffLimit", "todayLimit", "ownLimit", "maxLimit"]);

/**
 * Keeps money as the digits the server sent. As a JavaScript number, a large balance
 * would be rounded and could show the wrong cents. Older browsers without context.source
 * fall back to a number, which is exact for ordinary balances.
 */
function keepExactMoney(key, value, context) {
  // Only numbers: a null amount must stay null, not become the text "null".
  return MONEY_FIELDS.has(key) && typeof value === "number" && context?.source ? context.source : value;
}

/** The server sets this cookie and checks that writes send the value back in a header. */
function csrfToken() {
  const match = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]+)/);
  return match ? decodeURIComponent(match[1]) : "";
}

/** randomUUID only exists on https and localhost, so other addresses build one from random bytes. */
function newIdempotencyKey() {
  if (crypto.randomUUID) return crypto.randomUUID();
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), (b) => b.toString(16).padStart(2, "0")).join("");
}

async function api(path, options = {}) {
  const init = { method: options.method ?? "GET", headers: { Accept: "application/json" } };
  if (options.body !== undefined) {
    init.headers["Content-Type"] = "application/json";
    init.body = JSON.stringify(options.body);
  }
  if (options.form !== undefined) {
    init.body = new URLSearchParams(options.form);
  }
  if (init.method !== "GET") {
    init.headers["X-XSRF-TOKEN"] = csrfToken();
  }
  // Sign-in and sign-out are handled by the gateway itself; every other write gets a key, so it
  // can be sent again when no answer came back without being carried out twice.
  const canRepeat = init.method !== "GET" && !path.startsWith("/api/auth/log");
  if (canRepeat) {
    init.headers["Idempotency-Key"] = newIdempotencyKey();
  }

  let response;
  for (let attempt = 1; ; attempt++) {
    try {
      response = await fetch(path, init);
    } catch {
      response = null;
    }
    const noAnswer = response === null || response.status === 502 || response.status === 504;
    if (!canRepeat || !noAnswer || attempt === 3) break;
    await new Promise((resolve) => setTimeout(resolve, attempt * 1000));
  }
  if (response === null) {
    throw new ApiError(canRepeat
      ? "Could not reach the server, so this may or may not have been applied. Check before trying again."
      : "Could not reach the server. Check that it is running.", 0);
  }

  const text = await response.text();
  let data = null;
  try {
    data = text ? JSON.parse(text, keepExactMoney) : null;
  } catch {
    // Handled below: an error without a JSON body gets the generic message.
  }
  if (response.status === 401 && !options.expectSignedOut) {
    showLogin("Your session has ended. Please sign in again.");
  }
  if (!response.ok) {
    throw new ApiError(data?.detail ?? `The request failed (${response.status}).`, response.status, data?.errors, data);
  }
  return data;
}

/**
 * Fetches a file, such as a statement, and hands it to the browser to save. Errors come back as JSON,
 * the same as from api().
 */
async function download(path, fallbackName, type = "application/pdf") {
  let response;
  try {
    response = await fetch(path, { headers: { Accept: `${type}, application/json` } });
  } catch {
    throw new ApiError("Could not reach the server. Check that it is running.", 0);
  }
  if (response.status === 401) {
    showLogin("Your session has ended. Please sign in again.");
  }
  if (!response.ok) {
    let detail = null;
    try {
      detail = (await response.json())?.detail;
    } catch {
      // The generic message below.
    }
    throw new ApiError(detail ?? `The download failed (${response.status}).`, response.status);
  }
  const named = /filename="?([^";]+)"?/.exec(response.headers.get("Content-Disposition") ?? "");
  const url = URL.createObjectURL(await response.blob());
  const link = el("a", { href: url, download: named ? named[1] : fallbackName });
  document.body.append(link);
  link.click();
  link.remove();
  setTimeout(() => URL.revokeObjectURL(url), 60_000);
}

/** Builds elements with textContent, so API data can never be interpreted as HTML. */
function el(tag, props = {}, ...children) {
  const node = document.createElement(tag);
  for (const [key, value] of Object.entries(props)) {
    if (key === "class") node.className = value;
    else if (key === "onclick" || key === "onsubmit") node[key] = value;
    else if (key === "disabled") node.disabled = value;
    else if (value !== undefined && value !== null) node.setAttribute(key, value);
  }
  node.append(...children.filter((child) => child !== null && child !== undefined));
  return node;
}

// The API has no currency field, so amounts are shown without a symbol.
const moneyFormat = new Intl.NumberFormat(undefined, { minimumFractionDigits: 2, maximumFractionDigits: 2 });
const dateFormat = new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeStyle: "short" });
const titleCase = (word) => word.charAt(0) + word.slice(1).toLowerCase();
/** The name the customer gave an account, or its type ("Checking") when it has none. */
const accountName = (account) => account.nickname || titleCase(account.type);
/** An amount with its account's currency code, when that is not rupees, the bank's own currency. */
const inCurrency = (value, account) =>
  `${moneyFormat.format(value)}${account?.currency && account.currency !== "INR" ? ` ${account.currency}` : ""}`;

let toastTimer;
function toast(message, kind = "success") {
  const isError = kind === "error";
  const banner = $("toast");
  banner.className = `toast toast-${kind}`;
  banner.replaceChildren(el("span", { class: "toast-icon", "aria-hidden": "true" }, isError ? "!" : "✓"), message);
  banner.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { banner.hidden = true; }, isError ? 10000 : 7000);
}

function pager(page, onChange) {
  if (!page || page.totalPages <= 1) return null;
  return el("div", { class: "pager" },
    el("button", { type: "button", disabled: page.number === 0, onclick: () => onChange(page.number - 1) }, "Previous"),
    el("span", { class: "muted" }, `Page ${page.number + 1} of ${page.totalPages}`),
    el("button", { type: "button", disabled: page.number + 1 >= page.totalPages, onclick: () => onChange(page.number + 1) }, "Next"));
}

/* ---------- Loading ---------- */

async function loadCustomers(page = state.customerPage) {
  state.customers = await api(`/api/customers?page=${page}&size=${CUSTOMER_PAGE_SIZE}`);
  state.customerPage = page;
  renderCustomers();
}

/** Stepping back after the last row of the last page was deleted. */
async function reloadCustomersAfterDelete() {
  await loadCustomers();
  const { page } = state.customers;
  if (state.customers.content.length === 0 && page.totalPages > 0) {
    await loadCustomers(page.totalPages - 1);
  }
}

/** Each service keeps its own log, so one is shown at a time. That also keeps real page numbers. */
async function openAuditLog(source = "accounts", page = 0) {
  state.findAccount = false;
  state.help = null;
  state.loanBoard = null;
  state.dashboard = null;
  state.report = null;
  state.flagBoard = null;
  state.disputeBoard = null;
  state.dashboard = null;
  state.report = null;
  const version = ++selectionVersion;
  let audit = { source, entries: { content: [], page: null }, actors: {} };
  let failure = null;
  try {
    const entries = await api(`/api/${source}/audit?page=${page}&size=${AUDIT_PAGE_SIZE}`);
    const ids = [...new Set(entries.content.map((entry) => entry.actorUserId).filter((id) => id !== null))];
    const actors = ids.length ? await api(`/api/auth/audit/actors?ids=${ids.join(",")}`) : {};
    audit = { source, entries, actors };
  } catch (error) {
    failure = error.message;
  }
  if (version !== selectionVersion) return;
  state.audit = audit;
  state.customer = null;
  state.account = null;
  state.detailError = failure;
  renderCustomers();
  renderDetail();
}

function closeAuditLog() {
  selectionVersion++;
  state.audit = null;
  state.detailError = null;
  renderDetail();
}

/** Back to the welcome screen. Only staff have one; a customer's own page is all they see. */
function closeCustomer() {
  selectionVersion++;
  state.customer = null;
  state.account = null;
  state.loan = null;
  state.card = null;
  state.detailError = null;
  renderCustomers();
  renderDetail();
}

async function selectCustomer(id) {
  state.findAccount = false;
  state.transactionSearch = null;
  state.audit = null;
  state.help = null;
  state.loanBoard = null;
  state.dashboard = null;
  state.report = null;
  state.flagBoard = null;
  state.disputeBoard = null;
  state.dashboard = null;
  state.report = null;
  const version = ++selectionVersion;
  try {
    const [customer, accounts, loans, cards, scheduled, payees, moneyRequests, disputes] = await Promise.all([
      api(`/api/customers/${id}`),
      fetchAllAccounts(id),
      fetchLoans(id),
      fetchCards(id),
      fetchScheduled(id),
      fetchPayees(id),
      fetchMoneyRequests(id),
      fetchDisputes(id),
    ]);
    if (version !== selectionVersion) return;
    state.customer = customer;
    state.accounts = accounts;
    state.loans = loans;
    state.cards = cards;
    state.scheduled = scheduled;
    state.payees = payees;
    state.moneyRequests = moneyRequests;
    state.disputes = disputes;
    state.notes = isStaff() ? await fetchNotes(id) : null;
    state.family = await fetchFamily(id);
    state.paymentAddress = await api(isStaff() ? `/api/payment-address?customerId=${id}` : "/api/payment-address").catch(() => undefined);
    state.bills = await fetchBills(id);
    state.childHistory = null;
    if (version !== selectionVersion) return;
    state.account = null;
    state.loan = null;
    state.card = null;
    state.detailError = null;
  } catch (error) {
    if (version !== selectionVersion) return;
    state.customer = null;
    state.account = null;
    state.detailError = error.message;
  }
  renderCustomers();
  renderDetail();
}

async function fetchAllAccounts(customerId) {
  const accounts = [];
  let page = 0;
  let totalPages = 1;
  while (page < totalPages) {
    const result = await api(`/api/accounts?customerId=${customerId}&page=${page}&size=100`);
    accounts.push(...result.content);
    totalPages = result.page.totalPages;
    page++;
  }
  return accounts;
}

async function selectAccount(id, transactionPage = 0) {
  const version = ++selectionVersion;
  if (state.transactionSearch?.accountId !== id) state.transactionSearch = null;
  try {
    const [account, transactions, allowance, summary, goal, spendingAlert, roundUp, categories, budgets, recurring, pots, fixedDeposits, recurringDeposits, sweep, nominees] = await Promise.all([
      api(`/api/accounts/${id}`),
      api(transactionsPath(id, transactionPage)),
      api(`/api/accounts/${id}/transfer-allowance`),
      // The rest of the page still works without the chart, the goal or the spending alert.
      api(`/api/accounts/${id}/summary?months=12`).catch(() => null),
      api(`/api/accounts/${id}/goal`).catch(() => undefined),
      api(`/api/accounts/${id}/spending-alert`).catch(() => undefined),
      api(`/api/accounts/${id}/round-up`).catch(() => undefined),
      api(`/api/accounts/${id}/categories`).catch(() => undefined),
      api(`/api/accounts/${id}/budgets`).catch(() => undefined),
      api(`/api/accounts/${id}/recurring`).catch(() => undefined),
      state.accounts.find((known) => known.id === id)?.type === "SAVINGS"
        ? api(`/api/accounts/${id}/pots`).catch(() => undefined) : undefined,
      api(`/api/accounts/${id}/fixed-deposits`).catch(() => undefined),
      api(`/api/accounts/${id}/recurring-deposits`).catch(() => undefined),
      api(`/api/accounts/${id}/sweep`).catch(() => undefined),
      // Refused for a joint holder: only the owner's.
      api(`/api/accounts/${id}/nominees`).catch(() => undefined),
    ]);
    if (version !== selectionVersion) return;
    state.account = account;
    state.goal = goal; // null: no goal; undefined: it could not be loaded
    state.spendingAlert = spendingAlert; // the same
    state.roundUp = roundUp; // the same
    state.categories = categories; // undefined: could not be loaded
    state.categoriesMonth = null; // this month
    state.budgets = budgets; // undefined: could not be loaded
    state.recurring = recurring; // the same
    state.pots = pots; // the same, and for accounts other than savings
    state.fixedDeposits = fixedDeposits; // undefined: could not be loaded
    state.recurringDeposits = recurringDeposits; // the same
    state.sweep = sweep; // null: off; undefined: could not be loaded
    state.nominees = nominees; // undefined: not this customer's to see, or could not be loaded
    state.holderNames = isStaff() ? await holderNames(account) : {};
    // Whose limit: the account's owner for staff, the signed-in customer (maybe a joint holder) otherwise.
    state.transferLimit = await api(isStaff() ? `/api/transfer-limit?customerId=${account.customerId}` : "/api/transfer-limit")
      .catch(() => undefined);
    if (version !== selectionVersion) return;
    state.loan = null;
    state.card = null;
    state.allowance = allowance;
    state.summary = summary;
    state.transactions = transactions;
    state.transactionPage = transactionPage;
    state.accounts = state.accounts.map((existing) => (existing.id === account.id ? account : existing));
    state.detailError = null;
  } catch (error) {
    if (version !== selectionVersion) return;
    state.detailError = error.message;
  }
  renderDetail();
}

/** One page of the open account's entries, narrowed by its search if there is one. */
function transactionsPath(accountId, page) {
  const search = state.transactionSearch;
  const query = search?.accountId === accountId && search.query ? `&${search.query}` : "";
  return `/api/accounts/${accountId}/transactions?page=${page}&size=${TRANSACTION_PAGE_SIZE}${query}`;
}

/** Fetches only the entries, for a new search or another page of one, leaving the rest of the page as it is. */
async function loadTransactions(page) {
  const accountId = state.account.id;
  const version = selectionVersion;
  try {
    const transactions = await api(transactionsPath(accountId, page));
    if (version !== selectionVersion || state.account?.id !== accountId) return;
    state.transactions = transactions;
    state.transactionPage = page;
    if (state.transactionSearch) state.transactionSearch.error = null;
  } catch (error) {
    if (version !== selectionVersion || !state.transactionSearch) return;
    state.transactionSearch.error = error.message;
  }
  renderDetail();
}

/* ---------- Rendering ---------- */

/** Initials on a colour that stays the same for each customer. */
function avatar(customer, extraClass = "") {
  const initials = `${customer.firstName.charAt(0)}${customer.lastName.charAt(0)}`.toUpperCase();
  return el("span", { class: `avatar avatar-${customer.id % 6} ${extraClass}`, "aria-hidden": "true" }, initials);
}

function welcomePanel() {
  if (!isStaff()) return el("div", { class: "panel" }, el("p", { class: "empty" }, "Nothing to show yet."));
  return el("div", { class: "panel welcome" },
    el("h2", {}, "Welcome back"),
    el("p", {}, "Pick a customer on the left to see their accounts, or add a new one."),
    el("div", { class: "welcome-tiles" },
      el("button", { type: "button", class: "welcome-tile tile-customers", onclick: openFirstCustomer },
        el("strong", {}, "Customers"), el("span", {}, "Open accounts and manage sign-ins.")),
      el("button", { type: "button", class: "welcome-tile tile-money", onclick: openFindAccount },
        el("strong", {}, "Money"), el("span", {}, "Deposit, withdraw and transfer.")),
      el("button", { type: "button", class: "welcome-tile tile-loans", onclick: () => openLoanBoard() },
        el("strong", {}, "Loans"), el("span", {}, "Decide on requests and follow repayments.")),
      el("button", { type: "button", class: "welcome-tile tile-audit", onclick: () => openAuditLog() },
        el("strong", {}, "Audit log"), el("span", {}, "See who changed what, and when.")),
      el("button", { type: "button", class: "welcome-tile tile-help", onclick: () => openHelp() },
        el("strong", {}, "Help requests",
          state.helpUnread > 0 ? el("span", { class: "count-badge" }, state.helpUnread > 99 ? "99+" : String(state.helpUnread)) : null),
        el("span", {}, state.helpUnread > 0
          ? `${state.helpUnread} with new messages from customers.`
          : "Answer customers' questions and write to them.")),
      el("button", { type: "button", class: "welcome-tile tile-flags", onclick: () => openFlagBoard() },
        el("strong", {}, "Flagged payments"), el("span", {}, "Check transfers that looked unusual.")),
      el("button", { type: "button", class: "welcome-tile tile-disputes", onclick: () => openDisputeBoard() },
        el("strong", {}, "Disputes"), el("span", {}, "Decide on payments customers reported.")),
      el("button", { type: "button", class: "welcome-tile tile-rates", onclick: () => openExchangeRates() },
        el("strong", {}, "Exchange rates"), el("span", {}, "Set the rates for USD, EUR, GBP and AED.")),
      el("button", { type: "button", class: "welcome-tile tile-rates", onclick: () => openBillers() },
        el("strong", {}, "Billers"), el("span", {}, "Keep the list of companies customers can pay bills to.")),
      el("button", { type: "button", class: "welcome-tile tile-approvals", onclick: () => openApprovals() },
        el("strong", {}, "Approvals"), el("span", {}, "Approve or turn down big actions colleagues asked for.")),
      el("button", { type: "button", class: "welcome-tile tile-staff", onclick: () => openStaff() },
        el("strong", {}, "Staff"), el("span", {}, "See who works here and what they may do.")),
      el("button", { type: "button", class: "welcome-tile tile-dashboard", onclick: () => openDashboard() },
        el("strong", {}, "Dashboard"), el("span", {}, "The bank at a glance: totals and what needs doing.")),
      el("button", { type: "button", class: "welcome-tile tile-report", onclick: () => openReport() },
        el("strong", {}, "Interest and fees"), el("span", {}, "Interest paid and taken, month by month."))));
}

/** The Customers tile: the first customer in the list, or the New customer form if there are none. */
function openFirstCustomer() {
  const first = state.customers.content[0];
  if (!first) {
    openCustomerDialog();
    return;
  }
  selectCustomer(first.id).then(() => $("customer-list").querySelector("button")?.focus());
}

/** The Money tile: money is moved on an account's page, so this finds the account first. */
function openFindAccount() {
  selectionVersion++;
  state.findAccount = true;
  state.audit = null;
  state.help = null;
  state.loanBoard = null;
  state.dashboard = null;
  state.report = null;
  state.flagBoard = null;
  state.disputeBoard = null;
  state.dashboard = null;
  state.report = null;
  state.customer = null;
  state.account = null;
  state.detailError = null;
  renderCustomers();
  renderDetail();
  $("detail").querySelector("input")?.focus();
}

function closeFindAccount() {
  state.findAccount = false;
  renderDetail();
}

function findAccountPanel() {
  const number = el("input", {
    name: "accountNumber", inputmode: "numeric", autocomplete: "off", maxlength: "12", placeholder: "12 digits",
    "aria-label": "Account number",
  });
  const error = el("span", { class: "field-error", role: "alert" });
  const open = el("button", { type: "submit", class: "primary" }, "Open account");

  const submit = async () => {
    const value = number.value.replace(/\s/g, "");
    if (!/^\d{12}$/.test(value)) {
      error.textContent = "Enter the 12-digit account number.";
      return;
    }
    error.textContent = "";
    open.disabled = true;
    try {
      const account = await api(`/api/accounts/by-number/${value}`);
      state.findAccount = false;
      await selectCustomer(account.customerId);
      await selectAccount(account.id);
      return;
    } catch (failure) {
      error.textContent = failure.status === 404 ? "No account has that number." : failure.message;
    }
    open.disabled = false;
  };

  return el("div", { class: "panel" },
    el("div", { class: "panel-head" },
      el("div", {},
        el("h2", {}, "Money"),
        el("p", { class: "muted" }, "Find the account to deposit into, withdraw from or transfer from.")),
      el("button", { type: "button", onclick: closeFindAccount }, "Close")),
    el("form", {
      class: "money-form",
      novalidate: "",
      onsubmit: (event) => { event.preventDefault(); submit(); },
    }, el("label", {}, "Account number", number), open),
    error,
    el("p", { class: "muted" }, "Or pick a customer on the left to see all of their accounts."));
}

function auditBadgeClass(action) {
  if (action.startsWith("MONEY") || action.startsWith("TRANSFER") || action.startsWith("LOAN") || action.startsWith("CARD")) {
    return "badge-money";
  }
  if (action.startsWith("LOGIN") || action.startsWith("PASSWORD")) return "badge-security";
  if (action.startsWith("HELP")) return "badge-records";
  return "badge-records";
}

function renderCustomers() {
  const list = $("customer-list");
  const { content, page } = state.customers;
  if (content.length === 0) {
    list.replaceChildren(el("li", { class: "empty" }, "No customers yet."));
  } else {
    list.replaceChildren(...content.map((customer) => el("li", {},
      el("button", {
        type: "button",
        class: "list-button",
        "aria-current": state.customer?.id === customer.id ? "true" : "false",
        onclick: () => selectCustomer(customer.id),
      }, avatar(customer), el("span", { class: "person-text" },
        `${customer.firstName} ${customer.lastName}`, el("small", {}, customer.email))))));
  }
  const controls = pager(page, (next) => loadCustomers(next).catch((error) => toast(error.message, "error")));
  $("customer-pager").replaceChildren(...(controls ? [controls] : []));
}

function renderDetail() {
  const detail = $("detail");
  const error = state.detailError ? el("p", { class: "banner-error", role: "alert" }, state.detailError) : null;
  if (state.help) {
    detail.replaceChildren(...[error, helpPanel()].filter(Boolean));
    return;
  }
  if (state.loanBoard) {
    detail.replaceChildren(...[error, loanBoardPanel()].filter(Boolean));
    return;
  }
  if (state.flagBoard) {
    detail.replaceChildren(...[error, flagBoardPanel()].filter(Boolean));
    return;
  }
  if (state.disputeBoard) {
    detail.replaceChildren(...[error, disputeBoardPanel()].filter(Boolean));
    return;
  }
  if (state.dashboard) {
    detail.replaceChildren(...[error, dashboardPanel()].filter(Boolean));
    return;
  }
  if (state.report) {
    detail.replaceChildren(...[error, reportPanel()].filter(Boolean));
    return;
  }
  if (state.audit) {
    detail.replaceChildren(...[error, auditPanel()].filter(Boolean));
    return;
  }
  if (!state.customer && state.findAccount) {
    detail.replaceChildren(...[error, findAccountPanel()].filter(Boolean));
    return;
  }
  if (!state.customer) {
    detail.replaceChildren(...[error, welcomePanel()].filter(Boolean));
    return;
  }
  detail.replaceChildren(...[error, customerPanel(), state.card ? cardPanel() : state.loan ? loanPanel() : state.account ? accountPanel() : null].filter(Boolean));
}

/** Everyone can see the setting. Only staff can change it. */
function transactionEmailsRow(customer) {
  const enabled = customer.transactionEmailsEnabled;
  const toggle = async () => {
    try {
      state.customer = await api(`/api/customers/${customer.id}/transaction-emails`, {
        method: "PUT",
        body: { enabled: !enabled },
      });
      state.detailError = null;
      toast(enabled ? "Transaction emails turned off." : "Transaction emails turned on.");
    } catch (error) {
      state.detailError = error.message;
    }
    renderDetail();
  };
  return el("div", { class: "notify-row" },
    el("div", {},
      el("strong", {}, "Transaction emails "),
      el("span", { class: `badge ${enabled ? "badge-money" : "badge-off"}` }, enabled ? "On" : "Off"),
      el("p", { class: "muted" }, enabled
        ? `An email goes to ${customer.email} whenever money moves: deposits, withdrawals, transfers, loans and card use.`
        : "No emails are sent when money moves.")),
    isStaff() ? el("button", { type: "button", onclick: toggle }, enabled ? "Turn off" : "Turn on") : null);
}

/** Only the customer turns this on or off; staff see it. */
function statementEmailsRow(customer) {
  const enabled = customer.statementEmailsEnabled;
  const toggle = async () => {
    try {
      state.customer = await api(`/api/customers/${customer.id}/statement-emails`, { method: "PUT", body: { enabled: !enabled } });
      toast(enabled ? "Statements won't be emailed any more." : "Your statements will be emailed every month, starting with this one.");
    } catch (error) {
      toast(error.message, "error");
    }
    renderDetail();
  };
  return el("div", { class: "notify-row" },
    el("div", {},
      el("strong", {}, "Monthly statements by email "),
      el("span", { class: `badge ${enabled ? "badge-money" : "badge-off"}` }, enabled ? "On" : "Off"),
      el("p", { class: "muted" }, isStaff()
        ? "Each month's PDF statements. Only the customer can change this."
        : `Each month's PDF statements, sent to ${customer.email} on the 1st. They show your account numbers and payments, so turn this on only if nobody else reads your email.`)),
    isStaff() ? null : el("button", { type: "button", onclick: toggle }, enabled ? "Turn off" : "Turn on"));
}

function customerPanel() {
  const { customer, accounts } = state;
  const accountItems = accounts.map((account) => el("li", {},
    el("button", {
      type: "button",
      class: `account-button account-${account.type.toLowerCase()}`,
      "aria-current": state.account?.id === account.id ? "true" : "false",
      onclick: () => selectAccount(account.id),
    },
    el("span", { class: "account-name" },
      el("span", { class: "account-icon", "aria-hidden": "true" }, account.type.charAt(0)),
      el("span", {}, accountName(account), isJoint(account) ? el("span", { class: "badge badge-off joint-badge" }, "Joint") : null,
        account.dormantSince ? el("span", { class: "badge badge-danger joint-badge" }, "Dormant") : null,
        el("small", { class: "number muted" }, account.accountNumber))),
    el("span", { class: "money" }, inCurrency(account.balance, account)))));

  return el("div", { class: "panel" },
    el("div", { class: "panel-head" },
      el("div", { class: "person" },
        avatar(customer, "avatar-large"),
        el("div", { class: "person-text" },
          el("h2", {}, `${customer.firstName} ${customer.lastName}`),
          el("p", { class: "muted" }, customer.email))),
      isStaff() ? el("div", { class: "button-row" },
        el("button", { type: "button", onclick: () => openCustomerDialog(customer) }, "Edit"),
        el("button", { type: "button", onclick: openSetLoginDialog }, "Set password"),
        el("button", { type: "button", class: "danger manager-only", onclick: confirmDeleteCustomer }, "Delete"),
        el("button", { type: "button", onclick: closeCustomer }, "Close")) : null),
    transactionEmailsRow(customer),
    statementEmailsRow(customer),
    notesSection(customer),
    messageCustomerSection(customer),
    familySection(customer),
    paymentAddressSection(customer),
    interestCertificateRow(customer),
    el("div", { class: "panel-head spaced-top" },
      el("h3", {}, "Accounts"),
      isStaff() ? el("button", { type: "button", onclick: openAccountDialog }, "New account") : null),
    accounts.length
      ? el("ul", { class: "account-list" }, ...accountItems)
      : el("p", { class: "empty" }, "This customer has no accounts yet."),
    ...cardsSection(),
    ...disputesSection(),
    ...moneyRequestsSection(),
    ...billsSection(),
    ...scheduledSection(),
    ...payeesSection(),
    ...loansSection());
}

/* ---------- Customer notes (staff only) ---------- */

/** The notes with their authors' names, or undefined when they can't be loaded (the rest of the page still works). */
async function fetchNotes(customerId) {
  try {
    const list = await api(`/api/customers/${customerId}/notes`);
    const ids = [...new Set(list.map((note) => note.authorUserId))];
    const actors = ids.length ? await api(`/api/auth/audit/actors?ids=${ids.join(",")}`).catch(() => ({})) : {};
    return { list, actors };
  } catch {
    return undefined;
  }
}

async function changeNotes(customerId, request, message) {
  const list = await request;
  const fresh = await fetchNotes(customerId);
  state.notes = fresh ?? { list, actors: state.notes?.actors ?? {} };
  toast(message);
  renderDetail();
}

/** Staff write to the customer first, for example about a flagged payment. It goes in their Help. */
function messageCustomerSection(customer) {
  if (!isStaff()) return null;
  return el("details", { class: "goal" },
    el("summary", {}, "Send a message"),
    el("p", { class: "muted" }, `It appears in ${customer.firstName}'s Help in the app, and they are emailed that they have a message. The email never contains the message itself.`),
    askForm(customer.id));
}

function notesSection(customer) {
  if (!isStaff() || state.notes === null) return null;
  if (state.notes === undefined) return el("p", { class: "muted" }, "Notes could not be loaded.");
  const { list, actors } = state.notes;
  const text = el("textarea", { name: "text", rows: "2", maxlength: "1000", placeholder: "For example: called on 3 Dec about a lost card", "aria-label": "New note" });
  const pinned = el("input", { type: "checkbox", name: "pinned" });
  const error = el("span", { class: "field-error", role: "alert" });
  const add = el("button", { type: "submit" }, "Add note");
  const items = list.map((note) => el("li", { class: `note${note.pinned ? " note-pinned" : ""}` },
    el("p", { class: "note-text" }, note.text),
    el("div", { class: "note-foot" },
      el("small", { class: "muted" },
        `${actors[note.authorUserId] ?? `User ${note.authorUserId}`} · ${dateFormat.format(new Date(note.createdAt))}`),
      note.pinned ? el("span", { class: "badge badge-off" }, "Pinned") : null,
      el("div", { class: "button-row" },
        el("button", {
          type: "button",
          onclick: () => changeNotes(customer.id,
            api(`/api/customers/${customer.id}/notes/${note.id}/pinned?pinned=${!note.pinned}`, { method: "PUT" }),
            note.pinned ? "Note unpinned." : "Note pinned to the top.").catch((failure) => toast(failure.message, "error")),
        }, note.pinned ? "Unpin" : "Pin"),
        el("button", {
          type: "button",
          onclick: () => openConfirm("Remove this note?", "It will be gone for all staff.", () =>
            changeNotes(customer.id, api(`/api/customers/${customer.id}/notes/${note.id}`, { method: "DELETE" }), "Note removed."), "Remove"),
        }, "Remove")))));
  return el("div", { class: "goal" },
    el("div", { class: "goal-head" }, el("h3", {}, "Notes"), el("span", { class: "badge badge-off" }, "Staff only")),
    el("p", { class: "muted" }, "For staff helping this customer next. The customer never sees these."),
    el("form", {
      class: "note-form",
      novalidate: "",
      onsubmit: async (event) => {
        event.preventDefault();
        if (!text.value.trim()) {
          error.textContent = "Write the note first.";
          return;
        }
        error.textContent = "";
        add.disabled = true;
        try {
          await changeNotes(customer.id, api(`/api/customers/${customer.id}/notes`, {
            method: "POST", body: { text: text.value.trim(), pinned: pinned.checked },
          }), "Note added.");
          return;
        } catch (failure) {
          error.textContent = failure.fieldErrors.text ?? failure.message;
        }
        add.disabled = false;
      },
    }, text, el("label", { class: "inline-check" }, pinned, " Pin to the top"), add),
    error,
    items.length ? el("ul", { class: "note-list" }, ...items) : el("p", { class: "empty" }, "No notes yet."));
}

function auditActor(entry, actors) {
  if (entry.actorUserId === null) return titleCase(entry.actorRole);
  const who = actors[entry.actorUserId] ?? `User ${entry.actorUserId}`;
  return `${who} (${entry.actorRole.toLowerCase()})`;
}

/** For example { balanceAfter: "5.00" } becomes "balance after: 5.00". */
function auditDetails(details) {
  return Object.entries(details)
    .map(([key, value]) => `${key.replace(/[A-Z]/g, (letter) => ` ${letter.toLowerCase()}`)}: ${value}`)
    .join(", ");
}

function auditPanel() {
  const { source, entries, actors } = state.audit;
  const select = el("select", { name: "source", "aria-label": "Which log" },
    ...Object.entries(AUDIT_SOURCES).map(([value, label]) => el("option", { value }, label)));
  select.value = source;
  select.onchange = () => openAuditLog(select.value);

  const rows = entries.content.map((entry) => el("tr", {},
    el("td", {}, dateFormat.format(new Date(entry.occurredAt))),
    el("td", {}, auditActor(entry, actors)),
    el("td", {}, el("span", { class: `badge ${auditBadgeClass(entry.action)}` }, titleCase(entry.action.replaceAll("_", " ")))),
    el("td", { class: "number" }, entry.targetId),
    el("td", { class: "wrap" }, auditDetails(entry.details))));

  return el("div", { class: "panel" },
    el("div", { class: "panel-head" },
      el("div", {},
        el("h2", {}, "Audit log"),
        el("p", { class: "muted" }, "Who changed what, newest first.")),
      el("button", { type: "button", onclick: closeAuditLog }, "Close")),
    el("label", { class: "audit-source" }, "Show", select),
    rows.length
      ? el("div", { class: "table-wrap" }, el("table", {},
          el("thead", {}, el("tr", {},
            el("th", { scope: "col" }, "Date"),
            el("th", { scope: "col" }, "Who"),
            el("th", { scope: "col" }, "Action"),
            el("th", { scope: "col" }, "Record"),
            el("th", { scope: "col" }, "Details"))),
          el("tbody", {}, ...rows)))
      : el("p", { class: "empty" }, "Nothing recorded here yet."),
    pager(entries.page, (next) => openAuditLog(source, next)));
}

/** The other account in a transfer: one of the customer's own is named, as is a saved payee. */
function otherAccountText(number) {
  const own = state.accounts?.find((account) => account.accountNumber === number);
  if (own) return `${accountName(own)} ${number}`;
  const payee = state.payees?.find((saved) => saved.accountNumber === number);
  return payee ? `${payee.name} ${number}` : number;
}

function entryLabel(entry) {
  if (entry.type === "TRANSFER_OUT") return `Transfer to ${otherAccountText(entry.counterpartyAccountNumber)}`;
  if (entry.type === "TRANSFER_IN") {
    return `Transfer from ${otherAccountText(entry.counterpartyAccountNumber)}${entry.originalCurrency
      ? ` (sent as ${moneyFormat.format(entry.originalAmount)} ${entry.originalCurrency})` : ""}`;
  }
  if (entry.type === "LOAN_PAYOUT") return "Loan paid in";
  if (entry.type === "LOAN_REPAYMENT") return "Loan repayment";
  if (entry.type === "CARD_PAYMENT") return "Credit card payment";
  if (entry.type === "ROUND_UP_OUT") return `Round-up to savings ${entry.counterpartyAccountNumber}`;
  if (entry.type === "ROUND_UP_IN") return `Round-up from ${entry.counterpartyAccountNumber}`;
  if (entry.type === "BILL_PAYMENT") return `Bill payment to ${entry.billerName}`;
  if (entry.type === "SWEEP_OUT") return `Auto-sweep to ${otherAccountText(entry.counterpartyAccountNumber)}`;
  if (entry.type === "SWEEP_IN") return `Auto-sweep from ${otherAccountText(entry.counterpartyAccountNumber)}`;
  if (entry.type === "OVERDRAFT_INTEREST") return "Overdraft interest";
  if (entry.type === "CASHBACK") return "Card cashback";
  if (entry.type === "FIXED_DEPOSIT_OUT") return "Fixed deposit opened";
  if (entry.type === "FIXED_DEPOSIT_IN") return "Fixed deposit paid out";
  if (entry.type === "RECURRING_DEPOSIT_OUT") return "Recurring deposit payment";
  if (entry.type === "RECURRING_DEPOSIT_IN") return "Recurring deposit paid out";
  if (entry.type === "REFUND") return "Refund of a disputed payment";
  return titleCase(entry.type);
}

/** Saves a PDF receipt for one transfer. */
function receiptButton(account, entry) {
  return el("button", {
    type: "button",
    class: "link-button entry-action",
    "aria-label": `Receipt for ${entryLabel(entry)}, ${moneyFormat.format(entry.amount)}`,
    onclick: async (event) => {
      const button = event.currentTarget;
      button.disabled = true;
      try {
        await download(`/api/accounts/${account.id}/transactions/${entry.id}/receipt`, `receipt-${entry.id}.pdf`);
      } catch (error) {
        toast(error.message, "error");
      } finally {
        button.disabled = false;
      }
    },
  }, "Receipt");
}

function savingsInterestText(account) {
  const rate = account.annualInterestRate == null ? "Earns interest"
    : `Earns ${Number(account.annualInterestRate).toFixed(2)}% a year`;
  const next = account.nextInterestOn ? ` Next payment on ${formatDay(account.nextInterestOn)}.` : "";
  return `${rate}, worked out on each day's closing balance and paid on the 1st of each month for the month before.${next}`;
}

/* ---------- Savings goal ---------- */

/** The goal's card on a savings account: how far along it is, or a button to set one. */
function savingsGoalSection(account, goal) {
  if (goal === undefined) return null; // Could not be loaded; the rest of the page still works.
  if (goal === null) {
    return el("div", { class: "goal goal-empty" },
      el("p", { class: "muted" }, "Saving for something? Set a goal to see how close you are."),
      el("button", { type: "button", onclick: () => openGoalDialog(account, null) }, "Set a goal"));
  }
  const percent = Math.max(0, Math.min(100, goal.percent));
  // Set through the style property: the page's content security policy blocks style attributes.
  const fill = el("span");
  fill.style.width = `${percent}%`;
  let detail;
  if (goal.reached) {
    detail = el("p", {}, el("span", { class: "badge badge-money" }, "Goal reached"), " Well done.");
  } else {
    const parts = [`${moneyFormat.format(goal.remaining)} to go.`];
    if (goal.perMonth != null) {
      parts.push(`Save ${moneyFormat.format(goal.perMonth)} a month to reach it by ${formatDay(goal.targetDate)}.`);
    } else if (goal.pastTargetDate) {
      parts.push(`The date you set, ${formatDay(goal.targetDate)}, has passed. Change the goal to pick a new one.`);
    }
    detail = el("p", { class: "muted" }, parts.join(" "));
  }
  return el("div", { class: "goal" },
    el("div", { class: "goal-head" },
      el("h3", {}, goal.name),
      el("div", { class: "button-row" },
        el("button", { type: "button", onclick: () => openGoalDialog(account, goal) }, "Change"),
        el("button", { type: "button", onclick: () => confirmRemoveGoal(account, goal) }, "Remove"))),
    el("p", { class: "goal-amounts" },
      el("span", { class: "money" }, moneyFormat.format(goal.balance)),
      ` of ${moneyFormat.format(goal.targetAmount)} · ${percent}%`),
    el("div", {
      class: `goal-bar${goal.reached ? " goal-bar-done" : ""}`,
      role: "progressbar",
      "aria-label": `${goal.name}: ${percent}% saved`,
      "aria-valuemin": "0",
      "aria-valuemax": "100",
      "aria-valuenow": String(percent),
    }, fill),
    detail);
}

/* ---------- Transfers with a code ---------- */

/**
 * Sends a transfer. A large one comes back asking for the code just emailed (428): the customer is asked for it
 * and the transfer is sent again with it. Rejects if they close the dialog without sending it.
 */
async function sendTransfer(accountId, body) {
  try {
    return await api(`/api/accounts/${accountId}/transfer`, { method: "POST", body });
  } catch (error) {
    if (error.status !== 428 || !error.data?.confirmationId) throw error;
    return askForTransferCode(accountId, body, error.data);
  }
}

let codeRequest = null;

function askForTransferCode(accountId, body, asked) {
  return new Promise((resolve, reject) => {
    codeRequest = { accountId, body, confirmationId: asked.confirmationId, resolve, reject, done: false };
    const form = $("transfer-code-form");
    form.reset();
    showFormError(form, null);
    clearFieldErrors(form);
    $("transfer-code-message").textContent =
      `To send ${moneyFormat.format(body.amount)} to ${otherAccountText(body.toAccountNumber)}, enter the code we just emailed to ${asked.sentTo}. It works for ${asked.minutes} minutes, for this transfer only.`;
    $("transfer-code-dialog").showModal();
  });
}

$("transfer-code-dialog").addEventListener("close", () => {
  if (codeRequest && !codeRequest.done) codeRequest.reject(new ApiError("The transfer was not sent.", 0));
  codeRequest = null;
});

$("transfer-code-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  const request = codeRequest;
  const code = form.elements.code.value.trim();
  if (!/^\d{6}$/.test(code)) {
    form.querySelector("[data-error-for=code]").textContent = "Enter the 6 digits from the email.";
    return;
  }
  submitDialog($("transfer-code-dialog"), form, async () => {
    const sent = await api(`/api/accounts/${request.accountId}/transfer`, {
      method: "POST",
      body: { ...request.body, confirmationId: request.confirmationId, code },
    });
    request.done = true;
    request.resolve(sent);
  });
};

/* ---------- Overdraft ---------- */

/**
 * A checking account's overdraft: what it costs, for everyone; staff can also set the limit. Shown to customers
 * only when they have one.
 */
function overdraftSection(account) {
  const limit = Number(account.overdraftLimit ?? 0);
  if (!isStaff() && limit <= 0) return null;
  const rate = account.annualInterestRate == null ? "" : ` at ${Number(account.annualInterestRate).toFixed(2)}% a year`;
  const overdrawn = Number(account.balance) < 0;
  const text = limit > 0
    ? `This account can go down to −${moneyFormat.format(limit)}. Interest is charged${rate} on each day's overdrawn balance, taken on the 1st of each month for the month before.`
    : "No overdraft: the balance can't go below zero.";
  if (!isStaff()) {
    return el("div", { class: "goal" },
      el("div", { class: "goal-head" }, el("h3", {}, "Overdraft"),
        overdrawn ? el("span", { class: "badge badge-danger" }, "Overdrawn") : null),
      el("p", { class: "muted" }, text));
  }
  const input = el("input", { name: "limit", inputmode: "decimal", autocomplete: "off", value: limit > 0 ? account.overdraftLimit : "", placeholder: "0.00", "aria-label": "Overdraft limit" });
  const error = el("span", { class: "field-error", role: "alert" });
  const save = el("button", { type: "submit" }, "Save limit");
  return el("div", { class: "goal" },
    el("div", { class: "goal-head" }, el("h3", {}, "Overdraft"),
      overdrawn ? el("span", { class: "badge badge-danger" }, "Overdrawn") : null),
    el("p", { class: "muted" }, text),
    el("form", {
      class: "money-form manager-only",
      novalidate: "",
      onsubmit: async (event) => {
        event.preventDefault();
        const value = input.value.trim().replace(/,/g, "") || "0";
        if (!AMOUNT_PATTERN.test(value)) {
          error.textContent = "Enter an amount, with at most 2 decimals. 0 removes the overdraft.";
          return;
        }
        error.textContent = "";
        save.disabled = true;
        try {
          const result = await api(`/api/accounts/${account.id}/overdraft`, { method: "PUT", body: { limit: value } });
          if (!approvalAsked(result)) toast(Number(value) > 0 ? `Overdraft limit set to ${moneyFormat.format(value)}.` : "Overdraft removed.");
          await selectAccount(account.id);
          return;
        } catch (failure) {
          error.textContent = failure.fieldErrors.limit ?? failure.message;
        }
        save.disabled = false;
      },
    }, el("label", {}, "Overdraft limit", input), save),
    error);
}

/* ---------- Joint accounts ---------- */

/** Staff only: the names of everyone who holds the account, by customer id. A name that can't be had is left out. */
async function holderNames(account) {
  const ids = [account.customerId, ...(account.jointHolderIds ?? [])];
  const found = await Promise.all(ids.map((id) => api(`/api/customers/${id}`).catch(() => null)));
  return Object.fromEntries(found.filter(Boolean).map((customer) => [customer.id, `${customer.firstName} ${customer.lastName}`]));
}

const isJoint = (account) => (account.jointHolderIds?.length ?? 0) > 0;

/** Who holds the account: staff see and change it; a holder is told how a joint account works. */
const RELATIONSHIPS = {
  SPOUSE: "Husband or wife", CHILD: "Child", PARENT: "Parent", SIBLING: "Brother or sister", FRIEND: "Friend", OTHER: "Other",
};

/** Who gets the money if the owner dies. The owner changes them; staff only see them. */
function nomineesSection(account, nominees) {
  if (!nominees) return null;
  if (!nominees.length) {
    return el("div", { class: "goal goal-empty" },
      el("p", { class: "muted" }, isStaff() ? "No nominees named for this account." : "Name who should receive the money in this account if you die."),
      isStaff() ? null : el("button", { type: "button", onclick: () => openNomineesDialog(account, nominees) }, "Add nominees"));
  }
  return el("div", { class: "goal" },
    el("div", { class: "goal-head" },
      el("h3", {}, "Nominees"),
      isStaff() ? null : el("button", { type: "button", onclick: () => openNomineesDialog(account, nominees) }, "Change")),
    el("ul", { class: "recurring-list" }, ...nominees.map((nominee) => el("li", { class: "recurring-item" },
      el("span", {}, nominee.name, " ", el("span", { class: "muted" }, RELATIONSHIPS[nominee.relationship] ?? nominee.relationship)),
      el("span", { class: "money" }, `${nominee.sharePercent}%`)))),
    el("p", { class: "muted" }, "They receive the money in this account if its owner dies, once the bank has checked who they are."));
}

const MAX_NOMINEES = 4;

/** Four rows; one without a name is left out. */
function openNomineesDialog(account, nominees) {
  const rows = Array.from({ length: MAX_NOMINEES }, (_, i) => {
    const known = nominees[i];
    const label = `nominee ${i + 1}`;
    return {
      name: el("input", { maxlength: "100", autocomplete: "off", value: known?.name ?? "", placeholder: "Full name", "aria-label": `Name of ${label}` }),
      relationship: el("select", { "aria-label": `Relationship of ${label}` }, ...Object.entries(RELATIONSHIPS).map(([value, text]) =>
        el("option", value === known?.relationship ? { value, selected: "" } : { value }, text))),
      share: el("input", { inputmode: "numeric", autocomplete: "off", maxlength: "3", value: known ? String(known.sharePercent) : "", placeholder: "%", "aria-label": `Share of ${label} in percent` }),
    };
  });
  openFormDialog("Nominees", "Who should receive the money in this account if you die, and what share. The shares add up to 100%. Leave a name empty to leave that person out.",
    rows.map((row) => el("div", { class: "money-form" }, row.name, row.relationship, row.share)),
    "Save", async () => {
      const chosen = rows.filter((row) => row.name.value.trim()).map((row) => ({
        name: row.name.value.trim(), relationship: row.relationship.value, sharePercent: Number(row.share.value.trim().replace("%", "")),
      }));
      if (chosen.some((row) => !Number.isInteger(row.sharePercent) || row.sharePercent < 1)
        || (chosen.length && chosen.reduce((sum, row) => sum + row.sharePercent, 0) !== 100)) {
        throw new ApiError("Give each person a whole share, adding up to 100%.", 400);
      }
      await api(`/api/accounts/${account.id}/nominees`, { method: "PUT", body: { nominees: chosen } });
      toast(chosen.length ? "Nominees saved." : "Nominees removed.");
      await selectAccount(account.id);
    });
}

/** Says why money can't leave a dormant account; staff can reactivate it. */
function dormantSection(account) {
  if (!account.dormantSince) return null;
  const since = dayFormat.format(new Date(account.dormantSince));
  const button = isStaff() ? el("button", {
    type: "button",
    class: "manager-only",
    onclick: async () => {
      button.disabled = true;
      try {
        await api(`/api/accounts/${account.id}/reactivate`, { method: "POST" });
        toast("The account can be used again.");
        await selectAccount(account.id);
      } catch (error) {
        toast(error.message, "error");
        button.disabled = false;
      }
    },
  }, "Reactivate") : null;
  return el("div", { class: "goal" },
    el("div", { class: "goal-head" }, el("h3", {}, "Dormant account"), button),
    el("p", { class: "muted" }, isStaff()
      ? `Dormant since ${since}: not used for a long time. Money can come in, but not go out. Make sure it is the customer asking before you reactivate it.`
      : `Dormant since ${since}, because it was not used for a long time. Your money is safe and can still come in, but none can go out. To use it again, write to us under Help.`));
}

function jointSection(account) {
  const holders = account.jointHolderIds ?? [];
  const ownedByOther = state.customer && account.customerId !== state.customer.id;
  if (!holders.length) {
    return isStaff()
      ? el("div", { class: "goal goal-empty" },
        el("p", { class: "muted" }, "Make this a joint account to share it with another customer."),
        el("button", { type: "button", onclick: () => openHolderDialog(account) }, "Add joint holder"))
      : null;
  }
  if (!isStaff()) {
    return el("div", { class: "goal" },
      el("div", { class: "goal-head" }, el("h3", {}, "Joint account")),
      el("p", { class: "muted" }, `${ownedByOther ? "You hold this account with the customer who opened it" : `You share this account with ${holders.length === 1 ? "another customer" : `${holders.length} other customers`}`}. `
        + "Everyone who holds it can see it and send money from it. Each person's daily transfer limit counts only what they send."));
  }
  const name = (id) => state.holderNames?.[id] ?? `Customer ${id}`;
  return el("div", { class: "goal" },
    el("div", { class: "goal-head" },
      el("h3", {}, "Joint account"),
      holders.length < 3 ? el("button", { type: "button", onclick: () => openHolderDialog(account) }, "Add joint holder") : null),
    el("ul", { class: "recurring-list" },
      el("li", { class: "recurring-item" }, el("span", {}, name(account.customerId), " ", el("span", { class: "badge badge-off" }, "Owner"))),
      ...holders.map((id) => el("li", { class: "recurring-item" },
        el("span", {}, name(id)),
        el("button", { type: "button", onclick: () => confirmRemoveHolder(account, id, name(id)) }, "Remove")))),
    el("p", { class: "muted" }, "Every holder can see the account and send money from it. Loans, cards, round-ups and scheduled payments stay with the owner."));
}

let holderAccount = null;

function openHolderDialog(account) {
  holderAccount = account;
  const form = $("holder-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  $("holder-dialog").showModal();
}

function confirmRemoveHolder(account, customerId, name) {
  openConfirm(`Take ${name} off this account?`,
    "They will no longer see the account or be able to send money from it. Nothing else changes.",
    async () => {
      await api(`/api/accounts/${account.id}/holders/${customerId}`, { method: "DELETE" });
      toast(`${name} taken off the account.`);
      await selectAccount(account.id);
    }, "Take off");
}

/* ---------- Pay by QR code ---------- */

/** The link a QR code holds: this app, opened on a pay form for the account, perhaps with an amount. */
function payLink(accountNumber, amount) {
  return `${window.location.origin}/#pay=${accountNumber}${amount ? `&amount=${amount}` : ""}`;
}

let qrAccount = null;
let qrTimer;

function openQrDialog(account) {
  qrAccount = account;
  const form = $("qr-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  $("qr-account").textContent = `${accountName(account)} ${account.accountNumber}`;
  updateQr();
  $("qr-dialog").showModal();
}

/** Redraws the code a moment after the amount stops changing. An amount that isn't valid yet is left out. */
function updateQr() {
  clearTimeout(qrTimer);
  qrTimer = setTimeout(() => {
    const form = $("qr-form");
    const typed = form.elements.amount.value.trim().replace(/,/g, "");
    const valid = typed === "" || (AMOUNT_PATTERN.test(typed) && Number(typed) > 0);
    form.querySelector("[data-error-for=amount]").textContent = valid ? "" : "Enter an amount above zero, with at most 2 decimals.";
    const link = payLink(qrAccount.accountNumber, valid ? typed : "");
    $("qr-image").src = `/api/pay-qr?link=${encodeURIComponent(link)}`;
    $("qr-link").value = link;
    $("qr-caption").textContent = valid && typed
      ? `Scanning this pays ${moneyFormat.format(typed)} into this account.`
      : "Scanning this pays into this account. The person paying chooses the amount.";
  }, 300);
}

/** Read from the address once at start: who to pay, from a scanned code. Removed from the address bar straight away. */
const payLinkMatch = window.location.hash.match(/^#pay=(\d{12})(?:&amount=(\d{1,17}(?:\.\d{1,2})?))?$/);
let pendingPay = payLinkMatch ? { accountNumber: payLinkMatch[1], amount: payLinkMatch[2] ?? "" } : null;
if (payLinkMatch) history.replaceState(null, "", window.location.pathname);

let payingLink = null;

/** After sign-in: a customer who opened a pay link is asked which account to pay from. Staff can't send this way. */
function openPayLinkDialog() {
  if (!pendingPay || isStaff()) return;
  payingLink = pendingPay;
  pendingPay = null;
  const form = $("pay-link-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  const own = state.accounts.filter((account) => account.accountNumber !== payingLink.accountNumber);
  if (!own.length) {
    toast("You have no account to pay from.", "error");
    return;
  }
  form.elements.fromAccountId.replaceChildren(...own.map((account) =>
    el("option", { value: account.id }, `${accountName(account)} ${account.accountNumber} (${moneyFormat.format(account.available ?? account.balance)})`)));
  $("pay-link-to").textContent = otherAccountText(payingLink.accountNumber);
  form.elements.amount.value = payingLink.amount;
  $("pay-link-dialog").showModal();
}

/* ---------- Savings pots ---------- */

/** The savings account's pots: money put aside inside it, each with what is in it and how close to its target. */
function potsSection(account, pots) {
  if (pots === undefined) return null; // Could not be loaded; the rest of the page still works.
  const items = pots.pots.map((pot) => {
    let bar = null;
    if (pot.percent != null) {
      // Set through the style property: the page's content security policy blocks style attributes.
      const fill = el("span");
      fill.style.width = `${pot.percent}%`;
      bar = el("div", {
        class: `goal-bar${pot.percent >= 100 ? " goal-bar-done" : ""}`,
        role: "progressbar",
        "aria-label": `${pot.name}: ${pot.percent}% of its target`,
        "aria-valuemin": "0",
        "aria-valuemax": "100",
        "aria-valuenow": String(pot.percent),
      }, fill);
    }
    return el("li", { class: "pot" },
      el("div", { class: "goal-head" },
        el("strong", {}, pot.name),
        el("div", { class: "button-row" },
          el("button", { type: "button", onclick: () => openPotMoneyDialog(account, pot, "add") }, "Add"),
          el("button", { type: "button", disabled: Number(pot.amount) <= 0, onclick: () => openPotMoneyDialog(account, pot, "take") }, "Take out"),
          el("button", { type: "button", onclick: () => confirmRemovePot(account, pot) }, "Remove"))),
      el("p", { class: "goal-amounts" },
        el("span", { class: "money" }, moneyFormat.format(pot.amount)),
        pot.targetAmount != null ? ` of ${moneyFormat.format(pot.targetAmount)} · ${pot.percent}%` : ""),
      bar);
  });
  return el("div", { class: "goal" },
    el("div", { class: "goal-head" },
      el("h3", {}, "Pots"),
      el("button", { type: "button", disabled: pots.pots.length >= 10, onclick: () => openPotDialog(account) }, "New pot")),
    el("p", { class: "muted" }, items.length
      ? `Money in a pot stays in this account and earns interest, but can't be withdrawn or sent until you take it out. ${moneyFormat.format(pots.available)} is free to use.`
      : "Put money aside for different things, such as a holiday or car repairs. It stays in this account and earns interest."),
    items.length ? el("ul", { class: "pot-list" }, ...items) : null);
}

let potAccount = null;
let potMove = null;

function openPotDialog(account) {
  potAccount = account;
  const form = $("pot-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  $("pot-dialog").showModal();
}

function openPotMoneyDialog(account, pot, way) {
  potMove = { account, pot, way };
  const form = $("pot-money-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  $("pot-money-title").textContent = way === "add" ? `Add to ${pot.name}` : `Take out of ${pot.name}`;
  $("pot-money-message").textContent = way === "add"
    ? `${moneyFormat.format(state.pots.available)} of the balance is free to put in this pot.`
    : `This pot has ${moneyFormat.format(pot.amount)}. What you take out can be used again straight away.`;
  $("pot-money-dialog").showModal();
}

function confirmRemovePot(account, pot) {
  openConfirm(`Remove the ${pot.name} pot?`,
    Number(pot.amount) > 0
      ? `The ${moneyFormat.format(pot.amount)} in it stays in the account and can be used again.`
      : "The pot is empty, so nothing else changes.",
    async () => {
      await api(`/api/accounts/${account.id}/pots/${pot.id}`, { method: "DELETE" });
      toast("Pot removed.");
      await selectAccount(account.id);
    }, "Remove");
}

/* ---------- Fixed deposits ---------- */

/** Money locked away from this account, and a button to lock away more. */
function fixedDepositsSection(account, data) {
  if (data === undefined) return null; // Could not be loaded; the rest of the page still works.
  const items = data.deposits.map((deposit) => {
    const active = deposit.status === "ACTIVE";
    const rate = `${Number(deposit.annualRate).toFixed(2)}% a year for ${deposit.months} months`;
    return el("li", { class: "pot" },
      el("div", { class: "goal-head" },
        el("strong", { class: "money" }, moneyFormat.format(deposit.principal)),
        active
          ? el("button", { type: "button", onclick: () => confirmCloseDeposit(account, deposit) }, "Close early")
          : el("span", { class: "badge badge-off" }, deposit.status === "MATURED" ? "Paid out" : "Closed early")),
      el("p", { class: "muted" }, active
        ? `${rate}. Pays ${moneyFormat.format(deposit.interest)} in interest on ${formatDay(deposit.maturesOn)}.`
        : `${rate}. Paid out on ${formatDay(deposit.closedOn)} with ${moneyFormat.format(deposit.interest)} in interest.`));
  });
  const best = Math.max(...data.terms.map((term) => Number(term.annualRate)));
  return el("div", { class: "goal" },
    el("div", { class: "goal-head" },
      el("h3", {}, "Fixed deposits"),
      el("button", { type: "button", onclick: () => openDepositDialog(account, data) }, "New fixed deposit")),
    items.length
      ? el("ul", { class: "pot-list" }, ...items)
      : el("p", { class: "muted" }, `Lock money away for 3, 6 or 12 months and earn up to ${best.toFixed(2)}% a year. It comes back to this account with its interest.`));
}

let depositAccount = null;

function openDepositDialog(account, data) {
  depositAccount = account;
  const form = $("deposit-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  form.elements.months.replaceChildren(...data.terms.map((term) =>
    el("option", { value: term.months }, `${term.months} months at ${Number(term.annualRate).toFixed(2)}% a year`)));
  $("deposit-message").textContent = `Between ${moneyFormat.format(data.minAmount)} and ${moneyFormat.format(data.maxAmount)}. `
    + `You can close it early, but then it earns ${Number(data.earlyAnnualRate).toFixed(2)}% a year for the days it was held.`;
  updateDepositPreview();
  $("deposit-dialog").showModal();
}

/** Roughly what it will earn; the exact interest depends on the days in the months. */
function updateDepositPreview() {
  const form = $("deposit-form");
  const amount = form.elements.amount.value.trim().replace(/,/g, "");
  const term = state.fixedDeposits?.terms.find((one) => String(one.months) === form.elements.months.value);
  $("deposit-preview").textContent = term && AMOUNT_PATTERN.test(amount) && Number(amount) > 0
    ? `Earns about ${moneyFormat.format((Number(amount) * Number(term.annualRate) * term.months) / 1200)} in interest.`
    : "";
}

function confirmCloseDeposit(account, deposit) {
  openConfirm("Close this fixed deposit early?",
    `${moneyFormat.format(deposit.principal)} comes back to the account now with ${moneyFormat.format(deposit.interestIfClosedNow)} in interest. `
      + `If you wait until ${formatDay(deposit.maturesOn)} it earns ${moneyFormat.format(deposit.interest)}.`,
    async () => {
      await api(`/api/accounts/${account.id}/fixed-deposits/${deposit.id}/close`, { method: "POST" });
      toast("Fixed deposit closed. The money is back in the account.");
      await selectAccount(account.id);
    }, "Close early");
}

/* ---------- Recurring deposits ---------- */

/** The same amount saved from this account every month, and a button to start another. */
function recurringDepositsSection(account, data) {
  if (data === undefined) return null; // Could not be loaded; the rest of the page still works.
  const items = data.deposits.map((deposit) => {
    const active = deposit.status === "ACTIVE";
    const rate = `${moneyFormat.format(deposit.monthlyAmount)} a month for ${deposit.months} months at ${Number(deposit.annualRate).toFixed(2)}% a year`;
    const missed = deposit.paymentsMissed > 0 ? ` ${deposit.paymentsMissed} missed.` : "";
    const next = !deposit.nextPaymentOn ? "All payments made."
      : deposit.paymentLate ? `The payment due on ${formatDay(deposit.nextPaymentOn)} is waiting for enough money.`
        : `Next payment on ${formatDay(deposit.nextPaymentOn)}.`;
    return el("li", { class: "pot" },
      el("div", { class: "goal-head" },
        el("strong", { class: "money" }, `${moneyFormat.format(deposit.saved)} saved`),
        active
          ? el("button", { type: "button", onclick: () => confirmCloseRecurringDeposit(account, deposit) }, "Close early")
          : el("span", { class: "badge badge-off" }, deposit.status === "MATURED" ? "Paid out" : "Closed early")),
      el("p", { class: "muted" }, active
        ? `${rate}. ${deposit.paymentsMade} of ${deposit.months} payments made.${missed} ${next} Pays about ${moneyFormat.format(deposit.interest)} in interest on ${formatDay(deposit.maturesOn)}.`
        : `${rate}.${missed} Paid out on ${formatDay(deposit.closedOn)} with ${moneyFormat.format(deposit.interest)} in interest.`));
  });
  const best = Math.max(...data.terms.map((term) => Number(term.annualRate)));
  return el("div", { class: "goal" },
    el("div", { class: "goal-head" },
      el("h3", {}, "Recurring deposits"),
      el("button", { type: "button", onclick: () => openRecurringDepositDialog(account, data) }, "New recurring deposit")),
    items.length
      ? el("ul", { class: "pot-list" }, ...items)
      : el("p", { class: "muted" }, `Save the same amount every month for 6, 12 or 24 months and earn up to ${best.toFixed(2)}% a year. It all comes back to this account with its interest.`));
}

let recurringDepositAccount = null;

function openRecurringDepositDialog(account, data) {
  recurringDepositAccount = account;
  const form = $("recurring-deposit-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  form.elements.months.replaceChildren(...data.terms.map((term) =>
    el("option", { value: term.months }, `${term.months} months at ${Number(term.annualRate).toFixed(2)}% a year`)));
  $("recurring-deposit-message").textContent = `Between ${moneyFormat.format(data.minAmount)} and ${moneyFormat.format(data.maxAmount)} a month. `
    + `You can close it early, but then it earns ${Number(data.earlyAnnualRate).toFixed(2)}% a year for the days the money was held.`;
  updateRecurringDepositPreview();
  $("recurring-deposit-dialog").showModal();
}

/** Roughly what it will come to; the exact interest depends on the days in the months. */
function updateRecurringDepositPreview() {
  const form = $("recurring-deposit-form");
  const amount = form.elements.monthlyAmount.value.trim().replace(/,/g, "");
  const term = state.recurringDeposits?.terms.find((one) => String(one.months) === form.elements.months.value);
  if (!term || !AMOUNT_PATTERN.test(amount) || !(Number(amount) > 0)) {
    $("recurring-deposit-preview").textContent = "";
    return;
  }
  const saved = Number(amount) * term.months;
  // The first payment is held for all the months, the last for one.
  const interest = (Number(amount) * Number(term.annualRate) * term.months * (term.months + 1)) / 2400;
  $("recurring-deposit-preview").textContent = `Saves ${moneyFormat.format(saved)} and earns about ${moneyFormat.format(interest)} in interest.`;
}

function confirmCloseRecurringDeposit(account, deposit) {
  openConfirm("Close this recurring deposit early?",
    `${moneyFormat.format(deposit.saved)} comes back to the account now with ${moneyFormat.format(deposit.interestIfClosedNow)} in interest, and nothing more is saved. `
      + `If you keep it going until ${formatDay(deposit.maturesOn)} it earns about ${moneyFormat.format(deposit.interest)}.`,
    async () => {
      await api(`/api/accounts/${account.id}/recurring-deposits/${deposit.id}/close`, { method: "POST" });
      toast("Recurring deposit closed. The money is back in the account.");
      await selectAccount(account.id);
    }, "Close early");
}

let nicknameAccount = null;

function openNicknameDialog(account) {
  nicknameAccount = account;
  const form = $("nickname-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  form.elements.nickname.value = account.nickname ?? "";
  $("nickname-remove").hidden = !account.nickname;
  $("nickname-dialog").showModal();
}

/** Saves the name, or removes it when the box is left empty. */
async function saveNickname(account, nickname) {
  const updated = nickname
    ? await api(`/api/accounts/${account.id}/nickname`, { method: "PUT", body: { nickname } })
    : await api(`/api/accounts/${account.id}/nickname`, { method: "DELETE" });
  toast(updated.nickname ? `Account named "${updated.nickname}".` : "Name removed.");
  await selectAccount(account.id);
}

let goalAccount = null;

function openGoalDialog(account, goal) {
  goalAccount = account;
  const form = $("goal-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  form.querySelector("[data-goal-title]").textContent = goal ? "Change the savings goal" : "Set a savings goal";
  const today = new Date();
  form.elements.targetDate.min = `${today.getFullYear()}-${String(today.getMonth() + 1).padStart(2, "0")}-${String(today.getDate()).padStart(2, "0")}`;
  if (goal) {
    form.elements.name.value = goal.name;
    form.elements.targetAmount.value = goal.targetAmount;
    form.elements.targetDate.value = goal.targetDate ?? "";
  }
  $("goal-dialog").showModal();
}

function confirmRemoveGoal(account, goal) {
  openConfirm("Remove this goal?",
    `The goal "${goal.name}" will be removed. The money in the account stays where it is.`,
    async () => {
      await api(`/api/accounts/${account.id}/goal`, { method: "DELETE" });
      toast("Goal removed.");
      await selectAccount(account.id);
    }, "Remove");
}

/* ---------- Spending alert ---------- */

/** This month's money out against the amount the customer wants an email about, or a button to set one. */
function spendingAlertSection(account, alert) {
  if (alert === undefined) return null; // Could not be loaded; the rest of the page still works.
  if (alert === null) {
    return el("div", { class: "goal goal-empty" },
      el("p", { class: "muted" }, "Want an email if this month's spending goes over an amount you choose?"),
      el("button", { type: "button", onclick: () => openSpendingAlertDialog(account, null) }, "Set a spending alert"));
  }
  const percent = Math.max(0, Math.min(100, alert.percent));
  // Set through the style property: the page's content security policy blocks style attributes.
  const fill = el("span");
  fill.style.width = `${percent}%`;
  const detail = alert.passed
    ? el("p", {}, el("span", { class: "badge badge-danger" }, "Over"),
      " This month's spending is over your amount, so we've emailed you. Payments still go through as normal.")
    : el("p", { class: "muted" },
      `${moneyFormat.format(alert.remaining)} left this month before we email you. Payments are never stopped.`);
  return el("div", { class: "goal" },
    el("div", { class: "goal-head" },
      el("h3", {}, "Spending alert"),
      el("div", { class: "button-row" },
        el("button", { type: "button", onclick: () => openSpendingAlertDialog(account, alert) }, "Change"),
        el("button", { type: "button", onclick: () => confirmRemoveSpendingAlert(account) }, "Remove"))),
    el("p", { class: "goal-amounts" },
      el("span", { class: "money" }, moneyFormat.format(alert.spentThisMonth)),
      ` spent this month of ${moneyFormat.format(alert.amount)} · ${percent}%`),
    el("div", {
      class: `goal-bar spend-bar${alert.passed ? " spend-bar-over" : ""}`,
      role: "progressbar",
      "aria-label": `Spending alert: ${percent}% of the amount spent this month`,
      "aria-valuemin": "0",
      "aria-valuemax": "100",
      "aria-valuenow": String(percent),
    }, fill),
    detail);
}

let spendingAlertAccount = null;

function openSpendingAlertDialog(account, alert) {
  spendingAlertAccount = account;
  const form = $("spending-alert-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  form.querySelector("[data-spending-alert-title]").textContent = alert ? "Change the spending alert" : "Set a spending alert";
  if (alert) form.elements.amount.value = alert.amount;
  $("spending-alert-dialog").showModal();
}

function confirmRemoveSpendingAlert(account) {
  openConfirm("Remove the spending alert?",
    "You won't get an email about this account's spending any more. You can set a new alert at any time.",
    async () => {
      await api(`/api/accounts/${account.id}/spending-alert`, { method: "DELETE" });
      toast("Spending alert removed.");
      await selectAccount(account.id);
    }, "Remove");
}

/* ---------- Round-ups ---------- */

/** What the account's round-ups have saved, or an offer to turn them on when there is a savings account. */
function roundUpSection(account, roundUp) {
  if (roundUp === undefined) return null; // Could not be loaded; the rest of the page still works.
  const savings = state.accounts.filter((other) => other.type === "SAVINGS");
  if (roundUp === null) {
    if (!savings.length) return null; // Nowhere to put them yet.
    return el("div", { class: "goal goal-empty" },
      el("p", { class: "muted" }, "Round each payment up to the next 1, 5 or 10 and save the change automatically."),
      el("button", { type: "button", onclick: () => openRoundUpDialog(account, null) }, "Turn on round-ups"));
  }
  const target = state.accounts.find((other) => other.id === roundUp.savingsAccountId);
  const targetText = target ? `${accountName(target)} ${target.accountNumber}` : roundUp.savingsAccountNumber;
  return el("div", { class: "goal" },
    el("div", { class: "goal-head" },
      el("h3", {}, "Round-ups"),
      el("div", { class: "button-row" },
        el("button", { type: "button", onclick: () => openRoundUpDialog(account, roundUp) }, "Change"),
        el("button", { type: "button", onclick: () => confirmRemoveRoundUp(account) }, "Turn off"))),
    el("p", { class: "goal-amounts" },
      el("span", { class: "money" }, moneyFormat.format(roundUp.savedThisMonth)),
      ` saved this month · ${moneyFormat.format(roundUp.savedInTotal)} in total`),
    el("p", { class: "muted" },
      `Each payment out is rounded up to the next ${moneyFormat.format(roundUp.roundTo)} and the change goes to ${targetText}. `
      + "If there isn't enough money for the change, the payment still goes through without it."));
}

let roundUpAccount = null;

function openRoundUpDialog(account, roundUp) {
  roundUpAccount = account;
  const form = $("round-up-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  form.elements.savingsAccountId.replaceChildren(...state.accounts.filter((other) => other.type === "SAVINGS")
    .map((other) => el("option", { value: other.id, selected: other.id === roundUp?.savingsAccountId ? "" : null },
      `${accountName(other)} ${other.accountNumber}`)));
  if (roundUp) form.elements.roundTo.value = String(Number(roundUp.roundTo));
  $("round-up-title").textContent = roundUp ? "Change round-ups" : "Turn on round-ups";
  $("round-up-dialog").showModal();
}

function confirmRemoveRoundUp(account) {
  openConfirm("Turn off round-ups?",
    "Payments won't be rounded up any more. What has been saved stays in your savings account.",
    async () => {
      await api(`/api/accounts/${account.id}/round-up`, { method: "DELETE" });
      toast("Round-ups turned off.");
      await selectAccount(account.id);
    }, "Turn off");
}

/* ---------- Auto-sweep ---------- */

/** The savings accounts money can be swept to: rupee ones only. */
function sweepTargets() {
  return state.accounts.filter((other) => other.type === "SAVINGS" && (other.currency ?? "INR") === "INR");
}

/** What the account's auto-sweep has moved, or an offer to turn it on when there is a savings account. */
function sweepSection(account, sweep) {
  if (sweep === undefined) return null; // Could not be loaded; the rest of the page still works.
  if (sweep === null) {
    if (!sweepTargets().length || (account.currency ?? "INR") !== "INR") return null; // Nowhere for the money to go.
    return el("div", { class: "goal goal-empty" },
      el("p", { class: "muted" }, "Keep the amount you need in this account and move the rest to savings every day."),
      el("button", { type: "button", onclick: () => openSweepDialog(account, null) }, "Turn on auto-sweep"));
  }
  const target = state.accounts.find((other) => other.id === sweep.savingsAccountId);
  const targetText = target ? `${accountName(target)} ${target.accountNumber}` : sweep.savingsAccountNumber;
  return el("div", { class: "goal" },
    el("div", { class: "goal-head" },
      el("h3", {}, "Auto-sweep"),
      el("div", { class: "button-row" },
        el("button", { type: "button", onclick: () => openSweepDialog(account, sweep) }, "Change"),
        el("button", { type: "button", onclick: () => confirmRemoveSweep(account) }, "Turn off"))),
    el("p", { class: "goal-amounts" },
      el("span", { class: "money" }, moneyFormat.format(sweep.movedThisMonth)),
      ` moved this month · ${moneyFormat.format(sweep.movedInTotal)} in total`),
    el("p", { class: "muted" },
      `Once a day, anything over ${moneyFormat.format(sweep.keepAmount)} moves to ${targetText}. Next on ${formatDay(sweep.nextOn)}.`));
}

let sweepAccount = null;

function openSweepDialog(account, sweep) {
  sweepAccount = account;
  const form = $("sweep-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  form.elements.savingsAccountId.replaceChildren(...sweepTargets()
    .map((other) => el("option", { value: other.id, selected: other.id === sweep?.savingsAccountId ? "" : null },
      `${accountName(other)} ${other.accountNumber}`)));
  if (sweep) form.elements.keepAmount.value = Number(sweep.keepAmount).toFixed(2);
  $("sweep-title").textContent = sweep ? "Change auto-sweep" : "Turn on auto-sweep";
  $("sweep-dialog").showModal();
}

function confirmRemoveSweep(account) {
  openConfirm("Turn off auto-sweep?",
    "Money stays in this account from now on. What has been moved stays in your savings account.",
    async () => {
      await api(`/api/accounts/${account.id}/sweep`, { method: "DELETE" });
      toast("Auto-sweep turned off.");
      await selectAccount(account.id);
    }, "Turn off");
}

/* ---------- Regular payments ---------- */

/**
 * Payments the account sends again and again to the same place, found from its history, with a way to turn
 * one into a scheduled payment. Shown only when there are some.
 */
function recurringSection(account, recurring) {
  if (!recurring?.length) return null;
  const items = recurring.map((found) => {
    const amounts = Number(found.lowestAmount) === Number(found.highestAmount)
      ? moneyFormat.format(found.typicalAmount)
      : `about ${moneyFormat.format(found.typicalAmount)} (${moneyFormat.format(found.lowestAmount)} to ${moneyFormat.format(found.highestAmount)})`;
    return el("li", { class: "recurring-item" },
      el("div", {},
        el("strong", {}, otherAccountText(found.toAccountNumber)),
        el("p", { class: "muted" },
          `${amounts} every ${found.every === "WEEK" ? "week" : "month"}, paid ${found.times} times. `
          + `Last paid ${formatDay(found.lastPaidOn)}, next expected around ${formatDay(found.nextExpectedOn)}.`)),
      found.scheduled
        ? el("span", { class: "badge badge-money" }, "Scheduled")
        : found.every === "MONTH"
          ? el("button", { type: "button", onclick: () => openScheduledDialog({ account, found }) }, "Schedule it")
          : null);
  });
  return el("div", { class: "goal" },
    el("div", { class: "goal-head" }, el("h3", {}, "Regular payments")),
    el("p", { class: "muted" }, "Found from this account's transfers. Schedule one so it is sent on time without you."),
    el("ul", { class: "recurring-list" }, ...items));
}

/** Customers have a daily limit on the transfers they send themselves; staff transfers have none. */
function allowanceText({ dailyLimit, remainingToday }) {
  const remaining = moneyFormat.format(remainingToday);
  const limit = moneyFormat.format(dailyLimit);
  if (isStaff()) {
    return `This customer can still send ${remaining} of their ${limit} daily limit themselves today. Transfers made by staff have no limit.`;
  }
  return Number(remainingToday) > 0
    ? `You can send up to ${remaining} more today. Your daily transfer limit is ${limit}.`
    : `You have used today's transfer limit of ${limit}. You can send more tomorrow.`;
}

/* ---------- Daily transfer limit ---------- */

/** What makes up the limit, in words. limits is from /api/transfer-limit. */
function transferLimitText(limits) {
  const money = (value) => moneyFormat.format(value);
  const staff = isStaff();
  const parts = [];
  if (limits.todayLimit != null) {
    parts.push(staff
      ? `Raised to ${money(limits.todayLimit)} for today only. From tomorrow it is ${money(limits.usualLimit)} again.`
      : `The bank raised your limit to ${money(limits.todayLimit)} for today. From tomorrow it is ${money(limits.usualLimit)} again.`);
  } else {
    parts.push(staff
      ? `This customer can send up to ${money(limits.dailyLimit)} a day themselves.`
      : `You can send up to ${money(limits.dailyLimit)} a day yourself.`);
  }
  if (limits.staffLimit != null) {
    parts.push(`The bank's usual limit is ${money(limits.bankLimit)}; ${staff ? "staff gave this customer" : "you have"} ${money(limits.staffLimit)}.`);
  }
  if (limits.ownLimit != null) {
    parts.push(staff
      ? `The customer lowered their own limit to ${money(limits.ownLimit)}. Only they can remove that.`
      : `You lowered your own limit to ${money(limits.ownLimit)}.`);
  }
  if (limits.parentLimit != null) {
    parts.push(staff
      ? `Their parent or guardian set a limit of ${money(limits.parentLimit)}. Only the parent can change that.`
      : `Your parent or guardian set a limit of ${money(limits.parentLimit)}.`);
  }
  return parts.join(" ");
}

/**
 * A customer's daily transfer limit. Staff set it for good or for today only, or put it back to the bank's; a customer
 * can lower their own, but only the bank can raise it. Every change is emailed to the customer.
 */
function transferLimitSection(account, limits) {
  if (limits === undefined) return null;
  const input = el("input", { name: "limit", inputmode: "decimal", autocomplete: "off", placeholder: "0.00", "aria-label": "Daily transfer limit" });
  const error = el("span", { class: "field-error", role: "alert" });
  const save = el("button", { type: "submit" }, isStaff() ? "Save limit" : "Lower my limit");
  const todayOnly = el("input", { type: "checkbox", name: "todayOnly" });
  const change = async (request, done) => {
    error.textContent = "";
    try {
      if (!approvalAsked(await request)) toast(done);
      await selectAccount(account.id);
      return true;
    } catch (failure) {
      error.textContent = failure.fieldErrors.limit ?? failure.message;
      return false;
    }
  };
  const form = el("form", {
    class: isStaff() ? "money-form manager-only" : "money-form",
    novalidate: "",
    onsubmit: async (event) => {
      event.preventDefault();
      const value = input.value.trim().replace(/,/g, "");
      if (!AMOUNT_PATTERN.test(value)) {
        error.textContent = "Enter an amount, with at most 2 decimals.";
        return;
      }
      save.disabled = true;
      const done = isStaff()
        ? await change(api("/api/transfer-limit", { method: "PUT", body: { customerId: account.customerId, limit: value, todayOnly: todayOnly.checked } }),
          todayOnly.checked ? `Limit set to ${moneyFormat.format(value)} for today. The customer has been emailed.`
            : `Limit set to ${moneyFormat.format(value)}. The customer has been emailed.`)
        : await change(api("/api/transfer-limit/own", { method: "PUT", body: { limit: value } }),
          `Your daily limit is now ${moneyFormat.format(value)}.`);
      if (!done) save.disabled = false;
    },
  }, el("label", {}, isStaff() ? "New daily limit" : "Lower my daily limit to", input),
    isStaff() ? el("label", { class: "checkbox-row" }, todayOnly, "For today only") : null,
    save);
  const reset = isStaff()
    ? (limits.staffLimit != null || limits.todayLimit != null
      ? el("button", {
        type: "button",
        onclick: () => change(api(`/api/transfer-limit?customerId=${account.customerId}`, { method: "DELETE" }),
          `Back to the bank's limit of ${moneyFormat.format(limits.bankLimit)}. The customer has been emailed.`),
      }, "Back to the bank's limit")
      : null)
    : (limits.ownLimit != null
      ? el("button", {
        type: "button",
        onclick: () => change(api("/api/transfer-limit/own", { method: "DELETE" }), "Your lower limit was removed."),
      }, "Remove my lower limit")
      : null);
  return el("div", { class: "goal" },
    el("div", { class: "goal-head" }, el("h3", {}, "Daily transfer limit"),
      limits.todayLimit != null ? el("span", { class: "badge badge-off" }, "Today only") : null),
    el("p", { class: "muted" }, transferLimitText(limits)),
    isStaff()
      ? el("p", { class: "muted" }, `Up to ${moneyFormat.format(limits.maxLimit)}. The customer is emailed about every change. Transfers made by staff have no limit.`)
      : el("p", { class: "muted" }, limits.ownLimit != null
        ? `Remove your lower limit to go back to ${moneyFormat.format(limits.staffLimit ?? limits.bankLimit)}. To go higher, ask the bank through Help.`
        : "To raise it, ask the bank through Help."),
    form,
    reset ? el("div", { class: isStaff() ? "button-row manager-only" : "button-row" }, reset) : null,
    error);
}

function accountPanel() {
  const { account, transactions, allowance } = state;
  const amount = el("input", {
    name: "amount", inputmode: "decimal", autocomplete: "off", placeholder: "0.00", "aria-label": "Amount",
  });
  const amountError = el("span", { class: "field-error", role: "alert" });
  const deposit = el("button", { type: "submit", class: "primary" }, "Deposit");
  const withdraw = el("button", { type: "button" }, "Withdraw");
  const toAccount = el("input", {
    name: "toAccountNumber", autocomplete: "off", maxlength: "30", placeholder: "12 digits or name@bank",
    "aria-label": "To account number or payment name",
  });
  // Customers may only send transfers, so for them Transfer is the main button.
  const transfer = el("button", { type: isStaff() ? "button" : "submit", class: isStaff() ? "" : "primary" }, "Transfer");

  const submit = async (operation) => {
    const value = amount.value.trim();
    if (!AMOUNT_PATTERN.test(value) || Number(value) <= 0) {
      amountError.textContent = "Enter an amount above zero, with at most 2 decimals.";
      return;
    }
    let toAccountNumber = toAccount.value.trim();
    const byName = PAYMENT_NAME.test(toAccountNumber);
    if (operation === "transfer" && !byName && !/^\d{12}$/.test(toAccountNumber)) {
      amountError.textContent = "Enter the 12-digit account number, or a payment name such as ramu@bank.";
      return;
    }
    amountError.textContent = "";
    deposit.disabled = true;
    withdraw.disabled = true;
    transfer.disabled = true;
    try {
      // Sent as a string, because a JSON number could lose cents as a JavaScript double.
      let result;
      if (operation === "transfer") {
        // A payment name is looked up, and whose it is shown before sending, as is a conversion between currencies.
        const who = byName
          ? await api(`/api/payment-address/lookup?address=${encodeURIComponent(toAccountNumber)}`) : null;
        if (who) toAccountNumber = who.accountNumber;
        const quote = await api(`/api/exchange-rates/quote?fromAccountId=${account.id}&toAccountNumber=${toAccountNumber}&amount=${value}`);
        if (who || quote.fromCurrency !== quote.toCurrency) {
          confirmTransfer(account, toAccountNumber, quote, value, who);
          deposit.disabled = false;
          withdraw.disabled = false;
          transfer.disabled = false;
          return;
        }
        result = await sendTransfer(account.id, { toAccountNumber, amount: value });
      } else {
        result = await api(`/api/accounts/${account.id}/${operation}`, { method: "POST", body: { amount: value } });
      }
      if (approvalAsked(result)) {
        await selectAccount(account.id);
        return;
      }
      toast({ deposit: "Deposit completed.", withdraw: "Withdrawal completed.", transfer: "Transfer completed." }[operation]);
      await selectAccount(account.id);
      return;
    } catch (error) {
      amountError.textContent = error.fieldErrors.amount ?? error.fieldErrors.toAccountNumber ?? error.message;
    }
    deposit.disabled = false;
    withdraw.disabled = false;
    transfer.disabled = false;
  };
  withdraw.onclick = () => submit("withdraw");
  transfer.onclick = () => submit("transfer");

  const rows = transactions.content.map((entry) => {
    const isCredit = ["DEPOSIT", "TRANSFER_IN", "LOAN_PAYOUT", "INTEREST", "ROUND_UP_IN", "CASHBACK", "FIXED_DEPOSIT_IN", "RECURRING_DEPOSIT_IN", "SWEEP_IN", "REFUND"].includes(entry.type);
    return el("tr", {},
      el("td", {}, dateFormat.format(new Date(entry.createdAt))),
      el("td", {}, el("span", { class: "txn" },
        el("span", { class: `txn-icon ${isCredit ? "txn-in" : "txn-out"}`, "aria-hidden": "true" }, isCredit ? "↓" : "↑"),
        entryLabel(entry)),
        entry.category ? categoryChip(account, entry) : null,
        el("div", { class: "entry-actions" },
        ["TRANSFER_OUT", "TRANSFER_IN"].includes(entry.type) ? receiptButton(account, entry) : null,
        // Money sent to another of one's own accounts can simply be sent back.
        entry.type === "TRANSFER_OUT" && !state.accounts.some((own) => own.accountNumber === entry.counterpartyAccountNumber)
          ? reportButton("TRANSFER", entry, entryLabel(entry)) : null)),
      el("td", { class: `right number${isCredit ? " credit" : ""}` },
        `${isCredit ? "+" : "−"}${inCurrency(entry.amount, account)}`),
      el("td", { class: "right number" }, inCurrency(entry.balanceAfter, account)));
  });

  return el("div", { class: "panel" },
    el("div", { class: "panel-head" },
      el("div", {},
        el("h2", {}, account.nickname || `${titleCase(account.type)} account`),
        el("p", { class: "muted number" },
          account.nickname ? `${titleCase(account.type)} account · ${account.accountNumber}` : account.accountNumber)),
      el("div", { class: "button-row" },
        el("button", { type: "button", onclick: () => openNicknameDialog(account) },
          account.nickname ? "Rename" : "Name this account"),
        isStaff() ? null : el("button", { type: "button", onclick: () => openQrDialog(account) }, "Get paid by QR"),
        isStaff() ? el("button", { type: "button", class: "danger manager-only", onclick: confirmDeleteAccount }, "Delete account") : null)),
    el("div", { class: `balance-card balance-${account.type.toLowerCase()}` },
      el("p", { class: "balance-label" }, "Balance"),
      el("p", { class: "balance money" }, inCurrency(account.balance, account)),
      Number(account.setAside) > 0
        ? el("p", { class: "balance-label" },
          `${inCurrency(account.available, account)} available · ${inCurrency(account.setAside, account)} in pots`)
        : null,
      Number(account.overdraftLimit) > 0
        ? el("p", { class: "balance-label" },
          `${moneyFormat.format(account.available)} available, with a ${moneyFormat.format(account.overdraftLimit)} overdraft`)
        : null),
    dormantSection(account),
    account.type === "CHECKING" ? overdraftSection(account) : null,
    account.type === "SAVINGS" ? el("p", { class: "muted" }, savingsInterestText(account)) : null,
    jointSection(account),
    account.type === "SAVINGS" ? savingsGoalSection(account, state.goal) : null,
    account.type === "SAVINGS" ? potsSection(account, state.pots) : null,
    fixedDepositsSection(account, state.fixedDeposits),
    recurringDepositsSection(account, state.recurringDeposits),
    isStaff()
      ? el("form", {
          class: "money-form",
          novalidate: "",
          onsubmit: (event) => { event.preventDefault(); submit("deposit"); },
        }, el("label", {}, "Amount", amount), deposit, withdraw, payeePicker(toAccount, account.accountNumber),
          el("label", {}, "To account", toAccount), transfer)
      : el("form", {
          class: "money-form",
          novalidate: "",
          onsubmit: (event) => { event.preventDefault(); submit("transfer"); },
        }, payeePicker(toAccount, account.accountNumber), el("label", {}, "To account", toAccount),
          el("label", {}, "Amount", amount), transfer),
    amountError,
    allowance ? el("p", { class: "muted allowance" }, allowanceText(allowance)) : null,
    transferLimitSection(account, state.transferLimit),
    spendingSummary(state.summary),
    categorySection(account, state.categories),
    budgetSection(account, state.budgets),
    spendingAlertSection(account, state.spendingAlert),
    account.type === "CHECKING" ? roundUpSection(account, state.roundUp) : null,
    account.type === "CHECKING" ? sweepSection(account, state.sweep) : null,
    recurringSection(account, state.recurring),
    nomineesSection(account, state.nominees),
    accountStatementForm(account),
    el("h3", { class: "spaced-top" }, "Transactions"),
    transactionSearchForm(account),
    searchResultLine(transactions),
    rows.length
      ? el("div", { class: "table-wrap" }, el("table", {},
          el("thead", {}, el("tr", {},
            el("th", { scope: "col" }, "Date"),
            el("th", { scope: "col" }, "Type"),
            el("th", { scope: "col", class: "right" }, "Amount"),
            el("th", { scope: "col", class: "right" }, "Balance"))),
          el("tbody", {}, ...rows)))
      : el("p", { class: "empty" }, state.transactionSearch?.query ? "No transactions match this search." : "No transactions yet."),
    pager(transactions.page, (next) => (state.transactionSearch?.query ? loadTransactions(next) : selectAccount(account.id, next))));
}

/* ---------- Transaction search ---------- */

/** What the "What" list offers, and the API parameters each one sends. */
const SEARCH_KINDS = [
  ["", "Anything", []],
  ["in", "Money in", [["direction", "IN"]]],
  ["out", "Money out", [["direction", "OUT"]]],
  ["TRANSFER_OUT", "Transfers sent", [["type", "TRANSFER_OUT"]]],
  ["TRANSFER_IN", "Transfers received", [["type", "TRANSFER_IN"]]],
  ["DEPOSIT", "Deposits", [["type", "DEPOSIT"]]],
  ["WITHDRAWAL", "Withdrawals", [["type", "WITHDRAWAL"]]],
  ["BILL_PAYMENT", "Bill payments", [["type", "BILL_PAYMENT"]]],
  ["CARD_PAYMENT", "Credit card payments", [["type", "CARD_PAYMENT"]]],
  ["LOAN", "Loans", [["type", "LOAN_PAYOUT"], ["type", "LOAN_REPAYMENT"]]],
  ["INTEREST", "Interest", [["type", "INTEREST"]]],
  ["CASHBACK", "Card cashback", [["type", "CASHBACK"]]],
  ["FIXED_DEPOSIT", "Fixed deposits", [["type", "FIXED_DEPOSIT_OUT"], ["type", "FIXED_DEPOSIT_IN"]]],
  ["RECURRING_DEPOSIT", "Recurring deposits", [["type", "RECURRING_DEPOSIT_OUT"], ["type", "RECURRING_DEPOSIT_IN"]]],
  ["REFUND", "Refunds", [["type", "REFUND"]]],
  ["ROUND_UP", "Round-ups", [["type", "ROUND_UP_OUT"], ["type", "ROUND_UP_IN"]]],
  ["SWEEP", "Auto-sweep", [["type", "SWEEP_OUT"], ["type", "SWEEP_IN"]]],
];

/**
 * The account numbers a "Who" entry stands for: digits are (part of) a number; words are matched against
 * saved payees' names and this customer's other accounts ("savings"). Null when words match nothing.
 */
function searchAccountNumbers(text, ownNumber) {
  const trimmed = text.trim();
  if (!trimmed) return [];
  const digits = trimmed.replace(/[\s-]/g, "");
  if (/^\d+$/.test(digits)) return [digits];
  const needle = trimmed.toLowerCase();
  const numbers = new Set();
  for (const payee of state.payees) {
    if (payee.name.toLowerCase().includes(needle)) numbers.add(payee.accountNumber);
  }
  for (const other of state.accounts) {
    if (other.accountNumber !== ownNumber
      && `${other.type} account ${other.nickname ?? ""}`.toLowerCase().includes(needle)) {
      numbers.add(other.accountNumber);
    }
  }
  return numbers.size ? [...numbers].slice(0, 20) : null;
}

function transactionSearchForm(account) {
  const search = state.transactionSearch?.accountId === account.id ? state.transactionSearch : null;
  const values = search?.values ?? {};
  const who = el("input", {
    name: "who", autocomplete: "off", placeholder: "Payee or account no.", value: values.who ?? "",
  });
  const kind = el("select", { name: "kind" },
    ...SEARCH_KINDS.map(([value, text]) => el("option", { value, selected: value === (values.kind ?? "") ? "" : null }, text)));
  const from = el("input", { name: "from", type: "date", value: values.from ?? "" });
  const to = el("input", { name: "to", type: "date", value: values.to ?? "" });
  const min = el("input", { name: "min", inputmode: "decimal", autocomplete: "off", placeholder: "0.00", value: values.min ?? "" });
  const max = el("input", { name: "max", inputmode: "decimal", autocomplete: "off", placeholder: "0.00", value: values.max ?? "" });
  const error = el("span", { class: "field-error", role: "alert" }, search?.error ?? "");

  const onSubmit = (event) => {
    event.preventDefault();
    const entered = {
      who: who.value, kind: kind.value, from: from.value, to: to.value, min: min.value.trim(), max: max.value.trim(),
    };
    const params = new URLSearchParams();
    for (const [name, value] of SEARCH_KINDS.find(([option]) => option === entered.kind)[2]) params.append(name, value);
    if (entered.from && entered.to && entered.from > entered.to) {
      error.textContent = "The From date is after the To date.";
      return;
    }
    if (entered.from) params.append("from", entered.from);
    if (entered.to) params.append("to", entered.to);
    for (const [name, value, label] of [["minAmount", entered.min, "smallest"], ["maxAmount", entered.max, "largest"]]) {
      if (!value) continue;
      if (!AMOUNT_PATTERN.test(value)) {
        error.textContent = `Enter the ${label} amount as a number with at most 2 decimals.`;
        return;
      }
      params.append(name, value);
    }
    if (entered.min && entered.max && Number(entered.min) > Number(entered.max)) {
      error.textContent = "The smallest amount is more than the largest.";
      return;
    }
    const numbers = searchAccountNumbers(entered.who, account.accountNumber);
    if (numbers === null) {
      error.textContent = `No saved payee or account is called "${entered.who.trim()}". Try their account number.`;
      return;
    }
    if (numbers.some((number) => number.length > 12)) {
      error.textContent = "An account number has 12 digits.";
      return;
    }
    for (const number of numbers) params.append("accountNumber", number);
    state.transactionSearch = { accountId: account.id, open: true, values: entered, query: params.toString(), error: null };
    loadTransactions(0);
  };

  const clear = el("button", { type: "button" }, "Clear");
  clear.onclick = () => {
    state.transactionSearch = { accountId: account.id, open: true, values: {}, query: "", error: null };
    loadTransactions(0);
  };

  const details = el("details", { class: "txn-search", open: search?.open ? "" : null },
    el("summary", {}, "Search transactions"),
    el("form", { class: "money-form", novalidate: "", onsubmit: onSubmit },
      el("label", {}, "Who", who),
      el("label", {}, "What", kind),
      el("label", {}, "From", from),
      el("label", {}, "To", to),
      el("label", {}, "Amount from", min),
      el("label", {}, "Amount to", max),
      el("button", { type: "submit", class: "primary" }, "Search"),
      clear),
    error);
  details.addEventListener("toggle", () => {
    if (state.transactionSearch?.accountId === account.id) {
      state.transactionSearch.open = details.open;
    } else if (details.open) {
      state.transactionSearch = { accountId: account.id, open: true, values: {}, query: "", error: null };
    }
  });
  return details;
}

/** "3 transactions match", while a search is narrowing the list. */
function searchResultLine(transactions) {
  if (!state.transactionSearch?.query || !transactions.page) return null;
  const total = transactions.page.totalElements;
  if (total === 0) return null; // The empty-list line says so.
  return el("p", { class: "muted", role: "status" }, `${total} ${total === 1 ? "transaction matches" : "transactions match"} this search.`);
}

/** Months the account has been open, newest first, as "YYYY-MM" with a readable label. At most two years. */
function statementMonths(openedAt) {
  const opened = new Date(openedAt);
  const months = [];
  const label = new Intl.DateTimeFormat(undefined, { month: "long", year: "numeric" });
  for (let date = new Date(); months.length < 24; date = new Date(date.getFullYear(), date.getMonth() - 1, 1)) {
    if (date.getFullYear() * 12 + date.getMonth() < opened.getFullYear() * 12 + opened.getMonth()) break;
    const value = `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, "0")}`;
    months.push({ value, text: months.length === 0 ? `${label.format(date)} (so far)` : label.format(date) });
  }
  return months;
}

/* ---------- Spending categories ---------- */

const CATEGORY_LABELS = {
  GROCERIES: "Groceries",
  BILLS: "Bills",
  TRANSPORT: "Transport",
  EATING_OUT: "Eating out",
  SHOPPING: "Shopping",
  ENTERTAINMENT: "Entertainment",
  HEALTH: "Health",
  HOME: "Home",
  TRAVEL: "Travel",
  CASH: "Cash",
  SAVINGS: "Savings",
  LOANS_AND_CARDS: "Loans and cards",
  GIFTS: "Gifts",
  OTHER: "Other",
  UNSORTED: "Not sorted",
};

/** The small button under a payment out that shows its category and changes it. */
function categoryChip(account, entry) {
  const label = CATEGORY_LABELS[entry.category] ?? entry.category;
  return el("button", {
    type: "button",
    class: `category-chip${entry.category === "UNSORTED" ? " category-unsorted" : ""}`,
    "aria-label": `Category: ${label}. Change it`,
    onclick: () => openCategoryDialog(account, entry),
  }, entry.category === "UNSORTED" ? "Pick a category" : label);
}

let categoryEntry = null;

function openCategoryDialog(account, entry) {
  categoryEntry = { account, entry };
  const form = $("category-form");
  form.reset();
  showFormError(form, null);
  form.elements.category.replaceChildren(...Object.entries(CATEGORY_LABELS)
    .filter(([value]) => value !== "UNSORTED")
    .map(([value, text]) => el("option", { value, selected: value === entry.category ? "" : null }, text)));
  $("category-entry").textContent =
    `${entryLabel(entry)}, ${moneyFormat.format(entry.amount)} on ${dateFormat.format(new Date(entry.createdAt))}`;
  $("category-dialog").showModal();
}

/** Reloads the open account's entries and this month's breakdown after a category changed. */
async function refreshCategories(account) {
  const month = state.categoriesMonth;
  await selectAccount(account.id, state.transactionPage ?? 0);
  if (month) await loadCategoryMonth(account, month);
}

async function loadCategoryMonth(account, month) {
  const version = selectionVersion;
  let data;
  try {
    data = await api(`/api/accounts/${account.id}/categories?month=${month}`);
  } catch {
    data = undefined;
  }
  if (version !== selectionVersion || state.account?.id !== account.id) return;
  state.categories = data;
  state.categoriesMonth = month;
  renderDetail();
}

/** Money out per category in one month: a ranked bar list, one series, so no legend. */
function categorySection(account, data) {
  if (data === undefined) return null; // Could not be loaded; the rest of the page still works.
  const months = statementMonths(account.createdAt);
  const picker = el("select", { class: "category-month", "aria-label": "Month" },
    ...months.map((option) => el("option", { value: option.value, selected: option.value === data.month ? "" : null }, option.text)));
  // A listener, not an onchange attribute: the page's content security policy blocks inline handlers.
  picker.addEventListener("change", () => loadCategoryMonth(account, picker.value));
  const head = el("div", { class: "goal-head" }, el("h3", {}, "Spending by category"), picker);
  if (!data.categories.length) {
    return el("div", { class: "spaced-top" }, head,
      el("p", { class: "empty" }, "No money went out this month. Payments out will be grouped here."));
  }
  const top = Math.max(...data.categories.map((row) => Number(row.amount)));
  const total = Number(data.total);
  const list = el("div", { class: "category-chart" });
  const tooltip = el("div", { class: "chart-tooltip", role: "status", hidden: "" });
  const rows = data.categories.map((row) => {
    const label = CATEGORY_LABELS[row.category] ?? row.category;
    const share = total > 0 ? Math.round((Number(row.amount) / total) * 100) : 0;
    // Set through the style property: the page's content security policy blocks style attributes.
    const bar = el("span", { class: "category-bar bar-out" });
    bar.style.width = `${Math.max(1, (Number(row.amount) / top) * 100)}%`;
    const line = el("div", { class: "category-row", tabindex: "0",
      "aria-label": `${label}: ${moneyFormat.format(row.amount)}, ${share}% of money out, ${row.payments} ${row.payments === 1 ? "payment" : "payments"}` },
      el("span", { class: "category-name" }, label),
      el("span", { class: "category-track" }, bar),
      el("span", { class: "money category-amount" }, moneyFormat.format(row.amount)));
    const show = () => {
      tooltip.replaceChildren(
        el("strong", {}, label),
        el("div", { class: "chart-row" }, el("span", {}, "Spent"), moneyFormat.format(row.amount)),
        el("div", { class: "chart-row" }, el("span", {}, "Share of money out"), `${share}%`),
        el("div", { class: "chart-row" }, el("span", {}, "Payments"), String(row.payments)));
      tooltip.hidden = false;
      // Past the end of the bar: the bars are ranked, so the ones below are shorter and nothing is
      // covered. The longest bars leave no room, so there it sits before the bar's end instead.
      const end = line.offsetLeft + line.querySelector(".category-track").offsetLeft + bar.offsetWidth;
      const right = end + 8;
      tooltip.style.left = `${right + tooltip.offsetWidth <= list.clientWidth ? right : Math.max(0, end - 8 - tooltip.offsetWidth)}px`;
      tooltip.style.top = `${line.offsetTop}px`;
    };
    const hide = () => { tooltip.hidden = true; };
    line.addEventListener("pointerenter", show);
    line.addEventListener("pointerleave", hide);
    line.addEventListener("focus", show);
    line.addEventListener("blur", hide);
    return line;
  });
  list.append(...rows, tooltip);
  const unsorted = data.categories.find((row) => row.category === "UNSORTED");
  const table = el("details", { class: "chart-table" },
    el("summary", {}, "Show as a table"),
    el("div", { class: "table-wrap" }, el("table", {},
      el("thead", {}, el("tr", {},
        el("th", { scope: "col" }, "Category"),
        el("th", { scope: "col", class: "right" }, "Payments"),
        el("th", { scope: "col", class: "right" }, "Share"),
        el("th", { scope: "col", class: "right" }, "Spent"))),
      el("tbody", {}, ...data.categories.map((row) => el("tr", {},
        el("td", {}, CATEGORY_LABELS[row.category] ?? row.category),
        el("td", { class: "right number" }, String(row.payments)),
        el("td", { class: "right number" }, `${total > 0 ? Math.round((Number(row.amount) / total) * 100) : 0}%`),
        el("td", { class: "right number" }, moneyFormat.format(row.amount))))))));
  return el("div", { class: "spaced-top" }, head,
    el("p", { class: "muted" }, `${moneyFormat.format(data.total)} went out in ${monthLabel(data.month, "long")}.`
      + (unsorted ? " Pick a category for each payment under Transactions to sort the rest." : "")),
    list, table);
}

/* ---------- Category budgets ---------- */

/** This month's spending against each category budget, with a way to set one. */
function budgetSection(account, budgets) {
  if (budgets === undefined) return null; // Could not be loaded; the rest of the page still works.
  const head = el("div", { class: "goal-head" },
    el("h3", {}, "Budgets"),
    el("button", { type: "button", onclick: () => openBudgetDialog(account, null) }, "Set a budget"));
  if (!budgets.length) {
    return el("div", { class: "goal goal-empty" },
      el("p", { class: "muted" }, "Set a monthly budget for a category, such as Eating out, and we'll tell you at 80% and when you go over."),
      el("button", { type: "button", onclick: () => openBudgetDialog(account, null) }, "Set a budget"));
  }
  const rows = budgets.map((budget) => {
    const label = CATEGORY_LABELS[budget.category] ?? budget.category;
    const percent = Math.max(0, Math.min(100, budget.percent));
    // Set through the style property: the page's content security policy blocks style attributes.
    const fill = el("span");
    fill.style.width = `${percent}%`;
    const level = budget.over ? "over" : percent >= 80 ? "near" : "ok";
    return el("li", { class: "budget" },
      el("div", { class: "budget-head" },
        el("strong", {}, label),
        el("span", { class: "budget-figures" },
          el("span", { class: "money" }, moneyFormat.format(budget.spent)), ` of ${moneyFormat.format(budget.amount)}`,
          budget.over ? el("span", { class: "badge badge-danger" }, "Over") : null),
        el("div", { class: "button-row" },
          el("button", { type: "button", class: "small", onclick: () => openBudgetDialog(account, budget) }, "Change"),
          el("button", { type: "button", class: "small", onclick: () => confirmRemoveBudget(account, budget) }, "Remove"))),
      el("div", {
        class: `goal-bar spend-bar${level === "over" ? " spend-bar-over" : ""}`,
        role: "progressbar",
        "aria-label": `${label} budget: ${percent}% used this month`,
        "aria-valuemin": "0", "aria-valuemax": "100", "aria-valuenow": String(percent),
      }, fill),
      el("small", { class: "muted" }, budget.over
        ? `${moneyFormat.format(Number(budget.spent) - Number(budget.amount))} over this month. Payments still go through.`
        : `${moneyFormat.format(budget.remaining)} left this month · ${percent}% used`));
  });
  return el("div", { class: "goal" }, head, el("ul", { class: "budget-list" }, ...rows));
}

let budgetAccount = null;

function openBudgetDialog(account, budget) {
  budgetAccount = account;
  const form = $("budget-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  const taken = new Set((state.budgets ?? []).map((existing) => existing.category));
  form.elements.category.replaceChildren(...Object.entries(CATEGORY_LABELS)
    .filter(([value]) => value !== "UNSORTED" && (budget ? value === budget.category : !taken.has(value)))
    .map(([value, text]) => el("option", { value }, text)));
  form.elements.category.disabled = Boolean(budget);
  if (budget) form.elements.amount.value = budget.amount;
  $("budget-title").textContent = budget ? "Change the budget" : "Set a budget";
  $("budget-dialog").showModal();
}

function confirmRemoveBudget(account, budget) {
  const label = CATEGORY_LABELS[budget.category] ?? budget.category;
  openConfirm(`Remove the ${label} budget?`, "You won't be told about this category's spending any more.",
    async () => {
      await api(`/api/accounts/${account.id}/budgets/${budget.category}`, { method: "DELETE" });
      toast("Budget removed.");
      await selectAccount(account.id);
    }, "Remove");
}

/* ---------- Money in and out chart ---------- */

const SVG_NS = "http://www.w3.org/2000/svg";

function svg(tag, attributes = {}, ...children) {
  const node = document.createElementNS(SVG_NS, tag);
  for (const [key, value] of Object.entries(attributes)) node.setAttribute(key, value);
  node.append(...children.filter((child) => child !== null));
  return node;
}

const monthLabel = (month, style = "short") =>
  new Intl.DateTimeFormat(undefined, { month: style, year: style === "short" ? undefined : "numeric" })
    .format(new Date(`${month}-15T12:00:00`));

/** A round number just above the largest value, so the top gridline is a readable amount. */
function niceMax(value) {
  if (value <= 0) return 1;
  const step = 10 ** Math.floor(Math.log10(value));
  // Each divides into four round gridline steps, and none leaves much of the chart empty.
  return [1, 1.2, 1.6, 2, 2.4, 3, 4, 5, 6, 8, 10].map((m) => m * step).find((candidate) => candidate >= value);
}

/** A bar with its data end rounded (4px) and its baseline end square. */
function barPath(x, y, width, height) {
  const r = Math.min(4, width / 2, height);
  return `M${x},${y + height}V${y + r}Q${x},${y} ${x + r},${y}H${x + width - r}Q${x + width},${y} ${x + width},${y + r}V${y + height}Z`;
}

const compactMoney = new Intl.NumberFormat(undefined, { notation: "compact", maximumFractionDigits: 1 });

function spendingSummary(allMonths) {
  if (!allMonths?.length) return null;
  // On a phone, half a year at a size that can be read; the table still has all of them.
  const narrow = window.matchMedia("(max-width: 640px)").matches;
  const months = narrow ? allMonths.slice(-6) : allMonths;
  const hasMovement = months.some((m) => Number(m.moneyIn) > 0 || Number(m.moneyOut) > 0);
  const legend = el("div", { class: "chart-legend" },
    el("span", { class: "chart-key" }, el("span", { class: "chart-swatch swatch-in", "aria-hidden": "true" }), "Money in"),
    el("span", { class: "chart-key" }, el("span", { class: "chart-swatch swatch-out", "aria-hidden": "true" }), "Money out"));
  if (!hasMovement) {
    return el("div", {},
      el("h3", { class: "spaced-top" }, "Money in and out"),
      el("p", { class: "empty" }, "No money has moved in or out yet. Each month's totals will show here."));
  }

  const width = narrow ? 360 : 640;
  const height = narrow ? 200 : 220;
  const pad = { top: 12, right: 8, bottom: 26, left: 48 };
  const plotWidth = width - pad.left - pad.right;
  const plotHeight = height - pad.top - pad.bottom;
  const top = niceMax(Math.max(...months.flatMap((m) => [Number(m.moneyIn), Number(m.moneyOut)])));
  const y = (value) => pad.top + plotHeight - (value / top) * plotHeight;
  const slot = plotWidth / months.length;
  const barWidth = Math.max(4, Math.min(18, (slot - 10) / 2));
  const gap = 2;

  const chart = el("div", { class: "chart" });
  const tooltip = el("div", { class: "chart-tooltip", role: "status", hidden: "" });
  const hover = svg("rect", { class: "chart-hover", y: pad.top, height: plotHeight, width: slot, rx: 4, visibility: "hidden" });
  const plot = svg("svg", {
    viewBox: `0 0 ${width} ${height}`, role: "img",
    "aria-label": `Money in and out for each of the last ${months.length} months. The table below has the same figures.`,
  });

  for (let i = 0; i <= 4; i++) {
    const value = (top / 4) * i;
    plot.append(
      svg("line", { class: "chart-grid", x1: pad.left, x2: width - pad.right, y1: y(value), y2: y(value) }),
      svg("text", { class: "chart-axis-text", x: pad.left - 6, y: y(value) + 4, "text-anchor": "end" }, compactMoney.format(value)));
  }
  plot.append(hover);

  const showTooltip = (month, index) => {
    hover.setAttribute("x", pad.left + index * slot);
    hover.setAttribute("visibility", "visible");
    tooltip.replaceChildren(
      el("strong", {}, monthLabel(month.month, "long")),
      el("div", { class: "chart-row" }, el("span", {}, el("span", { class: "chart-swatch swatch-in" }), "Money in"), moneyFormat.format(month.moneyIn)),
      el("div", { class: "chart-row" }, el("span", {}, el("span", { class: "chart-swatch swatch-out" }), "Money out"), moneyFormat.format(month.moneyOut)),
      el("div", { class: "chart-row" }, el("span", {}, "Balance at the end"), moneyFormat.format(month.endBalance)));
    tooltip.hidden = false;
    // CSSOM, not a style attribute, so the page's content security policy allows it.
    const box = chart.getBoundingClientRect();
    // Beside the month's column, not over its bars: to the right if it fits, otherwise to the left.
    const columnLeft = ((pad.left + index * slot) / width) * box.width;
    const columnRight = ((pad.left + (index + 1) * slot) / width) * box.width;
    const left = columnRight + 8 + tooltip.offsetWidth <= box.width
      ? columnRight + 8 : Math.max(columnLeft - 8 - tooltip.offsetWidth, 0);
    tooltip.style.left = `${left}px`;
    // Inside the chart's top edge, so it never covers the heading or legend above.
    tooltip.style.top = `${(pad.top / height) * box.height}px`;
  };
  const hideTooltip = () => {
    tooltip.hidden = true;
    hover.setAttribute("visibility", "hidden");
  };

  months.forEach((month, index) => {
    const centre = pad.left + (index + 0.5) * slot;
    const inValue = Number(month.moneyIn);
    const outValue = Number(month.moneyOut);
    if (inValue > 0) {
      const h = Math.max(1, (inValue / top) * plotHeight);
      plot.append(svg("path", { class: "bar-in", d: barPath(centre - gap / 2 - barWidth, pad.top + plotHeight - h, barWidth, h) }));
    }
    if (outValue > 0) {
      const h = Math.max(1, (outValue / top) * plotHeight);
      plot.append(svg("path", { class: "bar-out", d: barPath(centre + gap / 2, pad.top + plotHeight - h, barWidth, h) }));
    }
    // Only every other month's name when they would crowd.
    if (months.length <= 8 || index % 2 === months.length % 2 || index === months.length - 1) {
      plot.append(svg("text", { class: "chart-axis-text", x: centre, y: height - 8, "text-anchor": "middle" }, monthLabel(month.month)));
    }
    // The whole month's column answers the pointer, not just the thin bars.
    const hit = svg("rect", { class: "chart-hit", x: pad.left + index * slot, y: pad.top, width: slot, height: plotHeight + pad.bottom });
    hit.addEventListener("pointerenter", () => showTooltip(month, index));
    hit.addEventListener("pointerleave", hideTooltip);
    plot.append(hit);
  });
  chart.append(plot, tooltip);

  const table = el("details", { class: "chart-table" },
    el("summary", {}, "Show as a table"),
    el("div", { class: "table-wrap" }, el("table", {},
      el("thead", {}, el("tr", {},
        el("th", { scope: "col" }, "Month"),
        el("th", { scope: "col", class: "right" }, "Money in"),
        el("th", { scope: "col", class: "right" }, "Money out"),
        el("th", { scope: "col", class: "right" }, "Balance at the end"))),
      el("tbody", {}, ...[...allMonths].reverse().map((month) => el("tr", {},
        el("td", {}, monthLabel(month.month, "long")),
        el("td", { class: "right number" }, moneyFormat.format(month.moneyIn)),
        el("td", { class: "right number" }, moneyFormat.format(month.moneyOut)),
        el("td", { class: "right number" }, moneyFormat.format(month.endBalance))))))));

  return el("div", {}, el("h3", { class: "spaced-top" }, "Money in and out"), legend, chart, table);
}

function accountStatementForm(account) {
  const months = statementMonths(account.createdAt);
  const month = el("select", { "aria-label": "Month" }, ...months.map((option) => el("option", { value: option.value }, option.text)));
  const error = el("span", { class: "field-error", role: "alert" });
  const pdfButton = el("button", { type: "submit" }, "Download PDF");
  const csvButton = el("button", { type: "button", title:"For Excel or another spreadsheet" },
    "Download CSV");
  const fetchFile = async (path, name, type) => {
    error.textContent = "";
    pdfButton.disabled = csvButton.disabled = true;
    try {
      await download(path, name, type);
    } catch (failure) {
      error.textContent = failure.message;
    }
    pdfButton.disabled = csvButton.disabled = false;
  };
  csvButton.addEventListener("click", () => fetchFile(
    `/api/accounts/${account.id}/statement.csv?month=${month.value}`,
    `transactions-${account.accountNumber}-${month.value}.csv`, "text/csv"));
  return el("div", {},
    el("h3", { class: "spaced-top" }, "Statements"),
    el("form", {
      class: "money-form",
      novalidate: "",
      onsubmit: (event) => {
        event.preventDefault();
        fetchFile(`/api/accounts/${account.id}/statement?month=${month.value}`,
          `statement-${account.accountNumber}-${month.value}.pdf`);
      },
    }, el("label", {}, "Month", month), pdfButton, csvButton),
    error,
    yearEndStatementForm(account));
}

/** The whole year in one PDF, for tax and records: each year since the account was opened, newest first. */
function yearEndStatementForm(account) {
  const thisYear = new Date().getFullYear();
  const opened = new Date(account.createdAt).getFullYear();
  const years = [];
  for (let year = thisYear; year >= Math.max(opened, thisYear - 6); year--) years.push(year);
  const year = el("select", { "aria-label": "Year" }, ...years.map((value) =>
    el("option", { value }, value === thisYear ? `${value} (so far)` : String(value))));
  // Last year first once it is over, as that is the one people usually want.
  if (years.includes(thisYear - 1)) year.value = String(thisYear - 1);
  const error = el("span", { class: "field-error", role: "alert" });
  const button = el("button", { type: "submit" }, "Download year-end statement");
  return el("div", {},
    el("form", {
      class: "money-form",
      novalidate: "",
      onsubmit: async (event) => {
        event.preventDefault();
        error.textContent = "";
        button.disabled = true;
        try {
          await download(`/api/accounts/${account.id}/statement/year?year=${year.value}`,
            `year-end-statement-${account.accountNumber}-${year.value}.pdf`);
        } catch (failure) {
          error.textContent = failure.message;
        }
        button.disabled = false;
      },
    }, el("label", {}, "Year", year), button),
    el("p", { class: "muted" }, "Money in and out, interest earned and the balance, for the whole year and month by month."),
    error);
}

/* ---------- Help ---------- */

const HELP_FILTERS = {
  WAITING_FOR_BANK: "Waiting for an answer",
  ANSWERED: "Answered",
  CLOSED: "Closed",
  ALL: "All",
};

/** The same question reads differently for each side: "waiting" means waiting for the bank. */
function helpStatusBadge(status, openedByBank = false) {
  const text = {
    WAITING_FOR_BANK: isStaff() ? "Needs an answer" : "Waiting for the bank",
    ANSWERED: isStaff() ? "Waiting for the customer" : openedByBank ? "From the bank" : "Answered",
    CLOSED: "Closed",
  }[status];
  const kind = { WAITING_FOR_BANK: "badge-security", ANSWERED: "badge-money", CLOSED: "badge-off" }[status];
  return el("span", { class: `badge ${kind}` }, text);
}

const FAQ = [
  ["How do I send money to someone?",
    "Open your account, enter the 12-digit number of the account you are paying and the amount, and press Transfer. The money arrives straight away."],
  ["How much can I send in a day?",
    "Your daily transfer limit, and how much of it is left today, are shown under the transfer form. The limit starts again at midnight."],
  ["I forgot my password.",
    "Sign out, then choose \"Forgot password?\" on the sign-in page. We email you a link that works once, for 30 minutes."],
  ["How do I change my password?",
    "Choose \"Change password\" at the top of the page. Use at least 12 characters."],
  ["How do I open another account?",
    "The bank opens accounts for you. Ask us below and say whether you would like a checking or a savings account."],
  ["Why didn't I get an email about a payment?",
    "Your page shows whether transaction emails are on. They can take a few minutes, and may land in your spam folder."],
  ["I think someone else knows my password.",
    "Change it straight away with \"Change password\", then tell us below so we can check your accounts."],
];

async function openHelp(filter = state.help?.filter ?? "WAITING_FOR_BANK", page = 0) {
  state.findAccount = false;
  state.audit = null;
  state.loanBoard = null;
  state.dashboard = null;
  state.report = null;
  state.flagBoard = null;
  state.disputeBoard = null;
  state.dashboard = null;
  state.report = null;
  const version = ++selectionVersion;
  const status = isStaff() && filter !== "ALL" ? `&status=${filter}` : "";
  let requests = { content: [], page: null };
  let failure = null;
  try {
    requests = await api(`/api/help-requests?page=${page}&size=${HELP_PAGE_SIZE}${status}`);
  } catch (error) {
    failure = error.message;
  }
  if (version !== selectionVersion) return;
  state.help = { filter, page, requests, request: null };
  await refreshHelpUnread();
  if (version !== selectionVersion) return;
  if (isStaff()) {
    state.customer = null;
    state.account = null;
  }
  state.detailError = failure;
  renderCustomers();
  renderDetail();
}

async function openHelpRequest(id) {
  const version = selectionVersion;
  try {
    const request = await api(`/api/help-requests/${id}`);
    if (version !== selectionVersion || !state.help) return;
    state.help.request = request;
    state.detailError = null;
    // Read now: the count on the Help button or tile goes down.
    api(`/api/help-requests/${id}/read`, { method: "POST" }).then(refreshHelpUnread).catch(() => {});
  } catch (error) {
    state.detailError = error.message;
  }
  renderDetail();
}

/** A customer goes back to their own page; staff to the welcome screen. */
function closeHelp() {
  selectionVersion++;
  state.help = null;
  state.detailError = null;
  renderDetail();
}

function backToHelpList() {
  openHelp(state.help.filter, state.help.page);
}

function helpPanel() {
  const { request } = state.help;
  return request ? helpConversationPanel(request) : helpOverviewPanel();
}

function helpOverviewPanel() {
  const { requests, filter } = state.help;
  const items = requests.content.map((request) => el("li", {},
    el("button", { type: "button", class: "help-item", onclick: () => openHelpRequest(request.id) },
      el("span", {},
        request.subject,
        el("small", {}, [
          isStaff() ? request.customerName ?? `Customer ${request.customerId}` : null,
          `last activity ${dateFormat.format(new Date(request.updatedAt))}`,
        ].filter(Boolean).join(" · "))),
      el("span", { class: "button-row" },
        request.unread ? el("span", { class: "badge badge-security" }, "New") : null,
        helpStatusBadge(request.status, request.openedByBank)))));
  const list = items.length
    ? el("ul", { class: "help-list" }, ...items)
    : el("p", { class: "empty" }, isStaff() ? "No questions here." : "No messages with the bank yet.");
  const pages = pager(requests.page, (next) => openHelp(filter, next));

  if (isStaff()) {
    const select = el("select", { name: "filter", "aria-label": "Which questions" },
      ...Object.entries(HELP_FILTERS).map(([value, label]) => el("option", { value }, label)));
    select.value = filter;
    select.onchange = () => openHelp(select.value);
    return el("div", { class: "panel" },
      el("div", { class: "panel-head" },
        el("div", {},
          el("h2", {}, "Help requests"),
          el("p", { class: "muted" }, "Conversations with customers, most recent activity first. To write to a customer first, open their page.")),
        el("button", { type: "button", onclick: closeHelp }, "Close")),
      el("label", { class: "help-filter" }, "Show", select),
      list,
      pages);
  }

  return el("div", { class: "panel" },
    el("div", { class: "panel-head" },
      el("div", {},
        el("h2", {}, "Help"),
        el("p", { class: "muted" }, "Answers to common questions, or ask us your own.")),
      el("button", { type: "button", onclick: closeHelp }, "Close")),
    el("h3", { class: "spaced-top" }, "Common questions"),
    el("div", { class: "faq" }, ...FAQ.map(([question, answer]) =>
      el("details", {}, el("summary", {}, question), el("p", {}, answer)))),
    el("h3", { class: "spaced-top" }, "Ask us a question"),
    el("p", { class: "muted" }, "We answer here, and email you when we do. Never send us your password."),
    askForm(),
    el("h3", { class: "spaced-top" }, "Your messages"),
    list,
    pages);
}

/** A customer asks the bank; with customerId, staff write to that customer first. */
function askForm(customerId = null) {
  const subject = el("input", { name: "subject", maxlength: "120", autocomplete: "off" });
  const subjectError = el("span", { class: "field-error" });
  const message = el("textarea", { name: "message", maxlength: "2000", rows: "4" });
  const messageError = el("span", { class: "field-error" });
  const formError = el("p", { class: "form-error", role: "alert", hidden: "" });
  const send = el("button", { type: "submit", class: "primary" }, customerId ? "Send message" : "Send question");

  const submit = async () => {
    subjectError.textContent = subject.value.trim() ? "" : "Say what it is about.";
    messageError.textContent = message.value.trim() ? "" : customerId ? "Write your message." : "Write your question.";
    formError.hidden = true;
    if (subjectError.textContent || messageError.textContent) return;
    send.disabled = true;
    try {
      const created = await api("/api/help-requests", {
        method: "POST",
        body: { subject: subject.value.trim(), message: message.value.trim(), customerId: customerId ?? undefined },
      });
      toast(customerId ? "Message sent. The customer has been emailed that they have a message." : "Question sent. We'll answer here.");
      await openHelp();
      await openHelpRequest(created.id);
      return;
    } catch (error) {
      subjectError.textContent = error.fieldErrors.subject ?? "";
      messageError.textContent = error.fieldErrors.message ?? "";
      if (!error.fieldErrors.subject && !error.fieldErrors.message) {
        formError.textContent = error.message;
        formError.hidden = false;
      }
    }
    send.disabled = false;
  };

  return el("form", { class: "help-form", novalidate: "", onsubmit: (event) => { event.preventDefault(); submit(); } },
    formError,
    el("label", {}, "Subject", subject, subjectError),
    el("label", {}, customerId ? "Message" : "Your question", message, messageError),
    el("div", { class: "actions" }, send));
}

function helpConversationPanel(request) {
  const closed = request.status === "CLOSED";
  const messages = request.messages.map((message) => {
    const customer = isStaff() ? request.customerName ?? "Customer" : "You";
    const author = message.fromBank ? (isStaff() ? "Bank staff" : "The bank") : customer;
    return el("div", { class: `message ${message.fromBank ? "message-from-bank" : "message-from-customer"}` },
      el("small", {}, `${author} · ${dateFormat.format(new Date(message.createdAt))}`),
      el("p", {}, message.body));
  });

  const reply = el("textarea", { name: "message", maxlength: "2000", rows: "3" });
  const replyError = el("span", { class: "field-error", role: "alert" });
  const send = el("button", { type: "submit", class: "primary" }, isStaff() ? "Send answer" : "Send");

  const submit = async () => {
    if (!reply.value.trim()) {
      replyError.textContent = "Write a message first.";
      return;
    }
    replyError.textContent = "";
    send.disabled = true;
    try {
      state.help.request = await api(`/api/help-requests/${request.id}/messages`, {
        method: "POST",
        body: { message: reply.value.trim() },
      });
      state.detailError = null;
      toast("Message sent.");
      renderDetail();
      return;
    } catch (error) {
      replyError.textContent = error.fieldErrors.message ?? error.message;
    }
    send.disabled = false;
  };

  const close = () => openConfirm("Close conversation", "Close this conversation? Nobody can reply to it after that.", async () => {
    state.help.request = await api(`/api/help-requests/${request.id}/close`, { method: "POST" });
    state.detailError = null;
    renderDetail();
    toast("Conversation closed.");
  }, "Close conversation");

  return el("div", { class: "panel" },
    el("div", { class: "panel-head" },
      el("div", {},
        el("h2", {}, request.subject),
        el("p", { class: "muted" },
          isStaff() && request.customerName ? `${request.customerName} · ` : "",
          helpStatusBadge(request.status, request.openedByBank))),
      el("div", { class: "button-row" },
        isStaff() ? el("button", { type: "button", onclick: () => selectCustomer(request.customerId) }, "Open customer") : null,
        closed ? null : el("button", { type: "button", class: "danger", onclick: close }, "Close conversation"),
        el("button", { type: "button", onclick: backToHelpList }, "Back"))),
    el("div", { class: "conversation" }, ...messages),
    closed
      ? el("p", { class: "empty" }, isStaff() ? "This question is closed." : "This question is closed. Ask a new one if you need more help.")
      : el("form", { class: "help-form", novalidate: "", onsubmit: (event) => { event.preventDefault(); submit(); } },
          el("label", {}, isStaff() ? "Answer" : "Reply", reply, replyError),
          el("div", { class: "actions" }, send)));
}

/* ---------- Loans ---------- */

const LOAN_FILTERS = {
  REQUESTED: "Waiting for a decision",
  ACTIVE: "Being repaid",
  ALL: "All",
};

const LOAN_STATUS = {
  REQUESTED: ["Waiting for a decision", "badge-security"],
  ACTIVE: ["Being repaid", "badge-money"],
  PAID_OFF: ["Paid off", "badge-records"],
  REJECTED: ["Not approved", "badge-off"],
  CANCELLED: ["Cancelled", "badge-off"],
};

function loanStatusBadge(loan) {
  if (loan.status === "ACTIVE" && loan.overdue) return el("span", { class: "badge badge-danger" }, "Payment overdue");
  const [text, kind] = LOAN_STATUS[loan.status];
  return el("span", { class: `badge ${kind}` }, text);
}

const dayFormat = new Intl.DateTimeFormat(undefined, { dateStyle: "medium" });
/** A due date is a calendar day, not a moment, so it is shown without converting time zones. */
const formatDay = (isoDate) => dayFormat.format(new Date(`${isoDate}T12:00:00`));

async function fetchLoans(customerId) {
  try {
    return (await api(`/api/loans?customerId=${customerId}&size=50`)).content;
  } catch {
    // The rest of the customer's page still works without loans.
    return [];
  }
}

async function selectLoan(id) {
  const version = ++selectionVersion;
  try {
    const loan = await api(`/api/loans/${id}`);
    if (version !== selectionVersion) return;
    state.loan = loan;
    state.account = null;
    state.card = null;
    state.loans = state.loans.map((existing) => (existing.id === loan.id ? loan : existing));
    state.detailError = null;
  } catch (error) {
    if (version !== selectionVersion) return;
    state.detailError = error.message;
  }
  renderDetail();
}

/** After a loan changes money, the customer's balances change too. */
async function refreshAfterLoanChange(loan) {
  const [accounts, loans] = await Promise.all([fetchAllAccounts(loan.customerId), fetchLoans(loan.customerId)]);
  state.accounts = accounts;
  state.loans = loans;
  state.loan = loan;
  state.detailError = null;
  renderDetail();
}

function loanItems() {
  return state.loans.map((loan) => el("li", {},
    el("button", {
      type: "button",
      class: "account-button account-loan",
      "aria-current": state.loan?.id === loan.id ? "true" : "false",
      onclick: () => selectLoan(loan.id),
    },
    el("span", { class: "account-name" },
      el("span", { class: "account-icon", "aria-hidden": "true" }, "L"),
      el("span", {}, `Loan of ${moneyFormat.format(loan.principal)}`,
        el("small", { class: "muted" }, `${loan.termMonths} months · ${loan.purpose}`))),
    loan.status === "ACTIVE"
      ? el("span", { class: "loan-owed" }, el("span", { class: "money" }, moneyFormat.format(loan.remainingPrincipal)),
          el("small", { class: "muted" }, "still owed"))
      : loanStatusBadge(loan))));
}

function loansSection() {
  const canApply = !isStaff() && state.accounts.length > 0;
  return [
    el("div", { class: "panel-head spaced-top" },
      el("h3", {}, "Loans"),
      canApply ? el("button", { type: "button", onclick: openLoanDialog }, "Apply for a loan") : null),
    state.loans.length
      ? el("ul", { class: "account-list" }, ...loanItems())
      : el("p", { class: "empty" }, isStaff() ? "This customer has no loans." : "You have no loans."),
  ];
}

function loanFact(label, value) {
  return el("div", { class: "fact" }, el("dt", {}, label), el("dd", {}, value));
}

function loanPanel() {
  const { loan } = state;
  const active = loan.status === "ACTIVE";
  const facts = el("dl", { class: "facts" },
    loanFact("Borrowed", el("span", { class: "money" }, moneyFormat.format(loan.principal))),
    loanFact("Interest", `${Number(loan.annualRate).toFixed(2)}% a year`),
    loanFact("Monthly payment", el("span", { class: "money" }, moneyFormat.format(loan.monthlyPayment))),
    loanFact("Length", `${loan.termMonths} months`),
    loanFact("Paid into", el("span", { class: "number" }, loan.accountNumber ?? `account ${loan.accountId}`)),
    loanFact("Asked for", dateFormat.format(new Date(loan.requestedAt))),
    loan.status === "ACTIVE" || loan.status === "PAID_OFF"
      ? loanFact("Payments made", `${loan.paymentsMade} of ${loan.termMonths}`) : null);

  return el("div", { class: "panel" },
    el("div", { class: "panel-head" },
      el("div", {},
        el("h2", {}, `Loan for ${loan.purpose}`),
        el("p", { class: "muted" }, loanStatusBadge(loan))),
      el("button", { type: "button", onclick: closeLoan }, "Close")),
    active ? el("div", { class: "balance-card balance-loan" },
      el("p", { class: "balance-label" }, "Still owed"),
      el("p", { class: "balance money" }, moneyFormat.format(loan.remainingPrincipal)),
      el("p", { class: "balance-label" }, loan.overdue
        ? `Next payment of ${moneyFormat.format(loan.nextPaymentAmount)} was due on ${formatDay(loan.nextPaymentDue)} and could not be taken: there was not enough money in account ${loan.accountNumber}. We try again every hour.`
        : `Next payment: ${moneyFormat.format(loan.nextPaymentAmount)} by ${formatDay(loan.nextPaymentDue)}.`)) : null,
    loan.status === "REJECTED" && loan.decisionNote
      ? el("p", { class: "notify-row" }, el("span", {}, el("strong", {}, "Reason: "), loan.decisionNote)) : null,
    loanActions(loan),
    facts,
    loan.repayments?.length ? repaymentTable(loan.repayments) : null);
}

function closeLoan() {
  selectionVersion++;
  state.loan = null;
  state.detailError = null;
  renderDetail();
}

function loanActions(loan) {
  const error = el("span", { class: "field-error", role: "alert" });
  const run = async (button, path, body, message) => {
    button.disabled = true;
    error.textContent = "";
    try {
      const updated = await api(`/api/loans/${loan.id}/${path}`, { method: "POST", body });
      toast(message);
      await refreshAfterLoanChange(updated);
      return;
    } catch (failure) {
      error.textContent = failure.fieldErrors.note ?? failure.message;
    }
    button.disabled = false;
  };

  if (loan.status === "REQUESTED" && isStaff()) {
    const approve = el("button", { type: "button", class: "primary" }, `Approve and pay ${moneyFormat.format(loan.principal)}`);
    approve.onclick = () => run(approve, "approve", undefined, "Loan approved and paid in.");
    const note = el("input", { name: "note", maxlength: "300", autocomplete: "off", placeholder: "Optional, shown to the customer" });
    const reject = el("button", { type: "submit", class: "danger" }, "Reject");
    return el("div", { class: "manager-only" },
      el("div", { class: "money-form" }, approve),
      el("form", {
        class: "money-form",
        novalidate: "",
        onsubmit: (event) => { event.preventDefault(); run(reject, "reject", { note: note.value.trim() || null }, "Loan rejected."); },
      }, el("label", {}, "Reason for rejecting", note), reject),
      error);
  }
  if (loan.status === "REQUESTED") {
    const cancel = el("button", { type: "button", class: "danger" }, "Cancel request");
    cancel.onclick = () => run(cancel, "cancel", undefined, "Loan request cancelled.");
    return el("div", {},
      el("p", { class: "muted" }, "We will look at your request and answer here."),
      el("div", { class: "button-row" }, cancel),
      error);
  }
  if (loan.status === "ACTIVE") {
    const repay = el("button", { type: "button", class: "primary" }, `Pay ${moneyFormat.format(loan.nextPaymentAmount)} ${loan.overdue ? "now" : "early"}`);
    repay.onclick = () => run(repay, "repay", undefined, loan.overdue ? "Repayment made." : "Repayment made early.");
    const payOff = el("button", { type: "button" }, `Pay off all ${moneyFormat.format(loan.remainingPrincipal)}`);
    payOff.onclick = () => openConfirm("Pay off loan",
      `Pay off the whole loan now? ${moneyFormat.format(loan.remainingPrincipal)} will be taken from account ${loan.accountNumber}. There is no fee for paying early.`,
      async () => {
        const updated = await api(`/api/loans/${loan.id}/pay-off`, { method: "POST" });
        toast("Loan paid off.");
        await refreshAfterLoanChange(updated);
      }, "Pay off");
    return el("div", {},
      el("div", { class: "money-form" }, repay, payOff),
      el("p", { class: "muted allowance" }, `Each payment is taken automatically from account ${loan.accountNumber} on its due date. Paying early moves the next one a month on.`),
      error);
  }
  return null;
}

function repaymentTable(repayments) {
  const rows = [...repayments].reverse().map((repayment) => el("tr", {},
    el("td", {}, dateFormat.format(new Date(repayment.createdAt))),
    el("td", { class: "right number" }, moneyFormat.format(repayment.amount)),
    el("td", { class: "right number" }, moneyFormat.format(repayment.interest)),
    el("td", { class: "right number" }, moneyFormat.format(repayment.remainingAfter))));
  return el("div", {},
    el("h3", { class: "spaced-top" }, "Repayments"),
    el("div", { class: "table-wrap" }, el("table", {},
      el("thead", {}, el("tr", {},
        el("th", { scope: "col" }, "Date"),
        el("th", { scope: "col", class: "right" }, "Paid"),
        el("th", { scope: "col", class: "right" }, "Of which interest"),
        el("th", { scope: "col", class: "right" }, "Still owed"))),
      el("tbody", {}, ...rows))));
}

/* The application form */

let loanOffer = null;

async function openLoanDialog() {
  const form = $("loan-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  form.elements.accountId.replaceChildren(...state.accounts.map((account) =>
    el("option", { value: account.id }, `${accountName(account)} ${account.accountNumber}`)));
  $("loan-quote").textContent = "";
  try {
    loanOffer ??= await api("/api/loans/offer");
    $("loan-limits").textContent = `You can borrow ${moneyFormat.format(loanOffer.minAmount)} to ${moneyFormat.format(loanOffer.maxAmount)}, `
      + `over ${loanOffer.minMonths} to ${loanOffer.maxMonths} months, at ${Number(loanOffer.annualRate).toFixed(2)}% a year.`;
  } catch (error) {
    $("loan-limits").textContent = "";
  }
  $("loan-dialog").showModal();
}

let quoteTimer;
let quoteVersion = 0;

/** Shows what the loan would cost as the customer types, a moment after they stop. */
function updateLoanQuote() {
  clearTimeout(quoteTimer);
  const form = $("loan-form");
  const amount = form.elements.amount.value.trim();
  const months = form.elements.months.value.trim();
  const target = $("loan-quote");
  if (!AMOUNT_PATTERN.test(amount) || !/^\d{1,3}$/.test(months)) {
    target.textContent = "";
    return;
  }
  const version = ++quoteVersion;
  quoteTimer = setTimeout(async () => {
    try {
      const quote = await api(`/api/loans/quote?amount=${amount}&months=${months}`);
      if (version !== quoteVersion) return;
      target.textContent = `${moneyFormat.format(quote.monthlyPayment)} a month for ${quote.months} months. `
        + `You would repay ${moneyFormat.format(quote.totalRepayable)} in all, of which ${moneyFormat.format(quote.totalInterest)} is interest.`;
    } catch (error) {
      if (version === quoteVersion) target.textContent = error.message;
    }
  }, 300);
}

/* Staff's list of loans across all customers */

async function openLoanBoard(filter = state.loanBoard?.filter ?? "REQUESTED", page = 0) {
  state.findAccount = false;
  state.audit = null;
  state.help = null;
  state.flagBoard = null;
  state.disputeBoard = null;
  state.dashboard = null;
  state.report = null;
  const version = ++selectionVersion;
  const status = filter === "ALL" ? "" : `&status=${filter}`;
  let loans = { content: [], page: null };
  const names = {};
  let failure = null;
  try {
    loans = await api(`/api/loans?page=${page}&size=${HELP_PAGE_SIZE}${status}`);
    // Loans know the customer's id only; names live in customer-service.
    const ids = [...new Set(loans.content.map((loan) => loan.customerId))];
    await Promise.all(ids.map(async (id) => {
      try {
        const customer = await api(`/api/customers/${id}`);
        names[id] = `${customer.firstName} ${customer.lastName}`;
      } catch {
        names[id] = `Customer ${id}`;
      }
    }));
  } catch (error) {
    failure = error.message;
  }
  if (version !== selectionVersion) return;
  state.loanBoard = { filter, page, loans, names };
  state.customer = null;
  state.account = null;
  state.loan = null;
  state.detailError = failure;
  renderCustomers();
  renderDetail();
}

function closeLoanBoard() {
  selectionVersion++;
  state.loanBoard = null;
  state.dashboard = null;
  state.report = null;
  state.flagBoard = null;
  state.disputeBoard = null;
  state.dashboard = null;
  state.report = null;
  state.detailError = null;
  renderDetail();
}

function loanBoardPanel() {
  const { filter, loans, names } = state.loanBoard;
  const select = el("select", { name: "filter", "aria-label": "Which loans" },
    ...Object.entries(LOAN_FILTERS).map(([value, label]) => el("option", { value }, label)));
  select.value = filter;
  select.onchange = () => openLoanBoard(select.value);

  const items = loans.content.map((loan) => el("li", {},
    el("button", {
      type: "button",
      class: "help-item",
      onclick: async () => {
        await selectCustomer(loan.customerId);
        await selectLoan(loan.id);
      },
    },
    el("span", {},
      `${names[loan.customerId]}: ${moneyFormat.format(loan.principal)} over ${loan.termMonths} months`,
      el("small", {}, `${loan.purpose} · asked ${dateFormat.format(new Date(loan.requestedAt))}`)),
    loanStatusBadge(loan))));

  return el("div", { class: "panel" },
    el("div", { class: "panel-head" },
      el("div", {},
        el("h2", {}, "Loans"),
        el("p", { class: "muted" }, "Requests to decide, and loans being repaid. Newest first.")),
      el("button", { type: "button", onclick: closeLoanBoard }, "Close")),
    el("label", { class: "help-filter" }, "Show", select),
    items.length ? el("ul", { class: "help-list" }, ...items) : el("p", { class: "empty" }, "No loans here."),
    pager(loans.page, (next) => openLoanBoard(filter, next)));
}

/* ---------- Flagged payments (staff) ---------- */

const FLAG_FILTERS = {
  OPEN: "Waiting for review",
  LOOKS_FINE: "Looked fine",
  FRAUD: "Fraud",
  ALL: "All",
};

const FLAG_REASONS = {
  LARGE_AMOUNT: "Large amount",
  NEW_PAYEE: "Large first payment to this account",
  RAPID: "Many transfers in a few minutes",
};

const FLAG_STATUS = {
  OPEN: ["badge-security", "Waiting"],
  LOOKS_FINE: ["badge-money", "Looked fine"],
  FRAUD: ["badge-danger", "Fraud"],
};

/* ---------- Staff dashboard ---------- */

/** The bank at a glance. Accounts, money, loans and cards come from account-service; customers and help from customer-service. */
async function openDashboard() {
  state.findAccount = false;
  state.audit = null;
  state.help = null;
  state.loanBoard = null;
  state.flagBoard = null;
  state.disputeBoard = null;
  state.report = null;
  const version = ++selectionVersion;
  let figures = null;
  let failure = null;
  const [customers, helpWaiting] = await Promise.all([
    api("/api/customers?size=1").then((found) => found.page.totalElements).catch(() => null),
    api("/api/help-requests?status=WAITING_FOR_BANK&size=1").then((found) => found.page.totalElements).catch(() => null),
  ]);
  try {
    figures = await api("/api/dashboard");
  } catch (error) {
    failure = error.message;
  }
  if (version !== selectionVersion) return;
  state.dashboard = { figures, customers, helpWaiting, loadedAt: new Date() };
  state.customer = null;
  state.account = null;
  state.loan = null;
  state.detailError = failure;
  renderCustomers();
  renderDetail();
}

function closeDashboard() {
  selectionVersion++;
  state.dashboard = null;
  state.report = null;
  state.detailError = null;
  renderDetail();
}

/** One figure with what it means. attention marks one that needs someone to act, with a word as well as colour. */
function statTile(label, value, note = null, attention = null) {
  return el("div", { class: `stat${attention ? " stat-attention" : ""}` },
    el("span", { class: "stat-label" }, label),
    el("strong", { class: "stat-value number" }, value),
    attention ? el("span", { class: "badge badge-danger" }, attention) : null,
    note ? el("span", { class: "stat-note muted" }, note) : null);
}

const count = (value) => (value == null ? "–" : new Intl.NumberFormat().format(value));

function dashboardPanel() {
  const { figures, customers, helpWaiting, loadedAt } = state.dashboard;
  const head = el("div", { class: "panel-head" },
    el("div", {},
      el("h2", {}, "Dashboard"),
      el("p", { class: "muted" }, `As of ${dateFormat.format(loadedAt)}.`)),
    el("div", { class: "button-row" },
      el("button", { type: "button", onclick: () => openDashboard() }, "Refresh"),
      el("button", { type: "button", onclick: closeDashboard }, "Close")));
  if (!figures) return el("div", { class: "panel" }, head);
  const needsAction = [
    statTile("Flagged payments to review", count(figures.openFlags), null, figures.openFlags > 0 ? "To review" : null),
    statTile("Disputes to decide", count(figures.openDisputes), null, figures.openDisputes > 0 ? "To decide" : null),
    statTile("Loan requests waiting", count(figures.loanRequestsWaiting), null, figures.loanRequestsWaiting > 0 ? "To decide" : null),
    statTile("Help requests waiting", count(helpWaiting), null, helpWaiting > 0 ? "To answer" : null),
    statTile("Overdrawn accounts", count(figures.overdrawnAccounts), `overdrawn by ${moneyFormat.format(figures.overdrawnBy)} in total`),
  ];
  const held = [
    statTile("Customers", count(customers), `${count(figures.customersWithAccounts)} with accounts`),
    statTile("Accounts", count(figures.accounts), `${count(figures.newAccountsThisMonth)} opened this month · ${count(figures.jointAccounts)} joint`),
    statTile("In checking accounts", moneyFormat.format(figures.heldInChecking)),
    statTile("In savings accounts", moneyFormat.format(figures.heldInSavings), `${moneyFormat.format(figures.setAsideInPots)} of it in pots`),
    statTile("Locked in fixed deposits", moneyFormat.format(figures.heldInFixedDeposits ?? 0), "not counted in the accounts"),
    statTile("Saved in recurring deposits", moneyFormat.format(figures.heldInRecurringDeposits ?? 0), "not counted in the accounts"),
    statTile("Lent in loans", moneyFormat.format(figures.loansOutstanding), `${count(figures.activeLoans)} active loans still to repay`),
    statTile("Owed on cards", moneyFormat.format(figures.owedOnCards), `${count(figures.activeCards)} open cards`),
  ];
  const rows = [...figures.lastDays].reverse().map((day) => el("tr", {},
    el("td", {}, formatDay(day.day)),
    el("td", { class: "right number" }, moneyFormat.format(day.moneyIn)),
    el("td", { class: "right number" }, moneyFormat.format(day.moneyOut)),
    el("td", { class: "right number" }, count(day.customerTransfers))));
  return el("div", { class: "panel" },
    head,
    el("h3", {}, "Needs looking at"),
    el("div", { class: "stat-grid" }, ...needsAction),
    el("h3", { class: "spaced-top" }, "Held, lent and owed"),
    el("div", { class: "stat-grid" }, ...held),
    el("h3", { class: "spaced-top" }, "The last 14 days"),
    el("p", { class: "muted" }, "Money in and out over all accounts, newest day first. Money moved between two accounts here counts on both sides."),
    el("div", { class: "table-wrap" }, el("table", {},
      el("thead", {}, el("tr", {},
        el("th", { scope: "col" }, "Day"),
        el("th", { scope: "col", class: "right" }, "Money in"),
        el("th", { scope: "col", class: "right" }, "Money out"),
        el("th", { scope: "col", class: "right" }, "Transfers sent by customers"))),
      el("tbody", {}, ...rows))));
}

/* ---------- Interest and fee report ---------- */

async function openReport(year = state.report?.year ?? new Date().getFullYear()) {
  state.findAccount = false;
  state.audit = null;
  state.help = null;
  state.loanBoard = null;
  state.flagBoard = null;
  state.disputeBoard = null;
  state.dashboard = null;
  const version = ++selectionVersion;
  let data = null;
  let failure = null;
  try {
    data = await api(`/api/reports/interest-and-fees?year=${year}`);
  } catch (error) {
    failure = error.message;
  }
  if (version !== selectionVersion) return;
  state.report = { year, data };
  state.customer = null;
  state.account = null;
  state.loan = null;
  state.detailError = failure;
  renderCustomers();
  renderDetail();
}

function closeReport() {
  selectionVersion++;
  state.report = null;
  state.detailError = null;
  renderDetail();
}

function reportPanel() {
  const { year, data } = state.report;
  const thisYear = new Date().getFullYear();
  const years = [];
  for (let option = thisYear; option >= thisYear - 9; option--) years.push(option);
  const picker = el("select", { "aria-label": "Year" }, ...years.map((value) =>
    el("option", { value, selected: value === year ? "" : null }, value === thisYear ? `${value} (so far)` : String(value))));
  picker.addEventListener("change", () => openReport(Number(picker.value)));
  const csv = el("button", { type: "button" }, "Download CSV");
  csv.addEventListener("click", async () => {
    csv.disabled = true;
    try {
      await download(`/api/reports/interest-and-fees.csv?year=${year}`, `interest-and-fees-${year}.csv`, "text/csv");
    } catch (failure) {
      toast(failure.message, "error");
    }
    csv.disabled = false;
  });
  const money = (value) => el("td", { class: "right number" }, moneyFormat.format(value));
  const row = (month, label, total = false) => el("tr", { class: total ? "total-row" : null },
    el(total ? "th" : "td", total ? { scope: "row" } : {}, label),
    money(month.savingsInterestPaid), money(month.overdraftInterest), money(month.loanInterest),
    money(month.cardInterest), money(month.earned), money(month.net));
  return el("div", { class: "panel" },
    el("div", { class: "panel-head" },
      el("div", {},
        el("h2", {}, "Interest and fees"),
        el("p", { class: "muted" }, "Interest the bank paid on savings, and took on overdrafts, loans and credit cards. Net is what it took less what it paid.")),
      el("div", { class: "button-row" }, el("label", {}, "Year ", picker), csv,
        el("button", { type: "button", onclick: closeReport }, "Close"))),
    data
      ? el("div", { class: "table-wrap" }, el("table", {},
          el("thead", {}, el("tr", {},
            el("th", { scope: "col" }, "Month"),
            el("th", { scope: "col", class: "right" }, "Savings interest paid"),
            el("th", { scope: "col", class: "right" }, "Overdraft interest"),
            el("th", { scope: "col", class: "right" }, "Loan interest"),
            el("th", { scope: "col", class: "right" }, "Card interest"),
            el("th", { scope: "col", class: "right" }, "Taken in"),
            el("th", { scope: "col", class: "right" }, "Net"))),
          el("tbody", {}, ...data.months.map((month) => row(month, monthLabel(month.month, "long")))),
          el("tfoot", {}, row(data.total, `Total ${year}`, true))))
      : null);
}

async function openFlagBoard(filter = state.flagBoard?.filter ?? "OPEN", page = 0) {
  state.findAccount = false;
  state.audit = null;
  state.help = null;
  state.loanBoard = null;
  state.dashboard = null;
  state.report = null;
  const version = ++selectionVersion;
  const status = filter === "ALL" ? "" : `&status=${filter}`;
  let flags = { content: [], page: null };
  let failure = null;
  try {
    flags = await api(`/api/payment-flags?page=${page}&size=${HELP_PAGE_SIZE}${status}`);
  } catch (error) {
    failure = error.message;
  }
  if (version !== selectionVersion) return;
  state.flagBoard = { filter, page, flags };
  state.customer = null;
  state.account = null;
  state.loan = null;
  state.detailError = failure;
  renderCustomers();
  renderDetail();
}

function closeFlagBoard() {
  selectionVersion++;
  state.flagBoard = null;
  state.disputeBoard = null;
  state.dashboard = null;
  state.report = null;
  state.detailError = null;
  renderDetail();
}

function flagBoardPanel() {
  const { filter, flags } = state.flagBoard;
  const select = el("select", { name: "filter", "aria-label": "Which flags" },
    ...Object.entries(FLAG_FILTERS).map(([value, label]) => el("option", { value }, label)));
  select.value = filter;
  select.addEventListener("change", () => openFlagBoard(select.value));

  const items = flags.content.map((flag) => {
    const [style, label] = FLAG_STATUS[flag.status] ?? ["badge-off", flag.status];
    return el("li", { class: "flag-item" },
      el("div", { class: "flag-main" },
        el("button", { type: "button", class: "link-button", onclick: () => selectCustomer(flag.customerId) },
          flag.customerName ?? `Customer ${flag.customerId}`),
        el("span", { class: "money" }, moneyFormat.format(flag.amount)),
        el("span", { class: `badge ${style}` }, label)),
      el("small", { class: "muted block" },
        `From ${flag.accountNumber} to ${flag.toAccountNumber} · ${dateFormat.format(new Date(flag.createdAt))}`),
      el("div", { class: "flag-reasons" }, ...flag.reasons.map((reason) =>
        el("span", { class: "badge badge-off" }, FLAG_REASONS[reason] ?? reason))),
      flag.reviewNote ? el("small", { class: "muted block" }, `Note: ${flag.reviewNote}`) : null,
      flag.status === "OPEN"
        ? el("div", { class: "button-row manager-only" },
            el("button", { type: "button", onclick: () => openFlagReview(flag, "LOOKS_FINE") }, "Looks fine"),
            el("button", { type: "button", class: "danger", onclick: () => openFlagReview(flag, "FRAUD") }, "Fraud"))
        : null);
  });

  return el("div", { class: "panel" },
    el("div", { class: "panel-head" },
      el("div", {},
        el("h2", {}, "Flagged payments"),
        el("p", { class: "muted" }, "Transfers customers sent that looked unusual. The customer was asked whether it was them. Nothing was stopped.")),
      el("button", { type: "button", onclick: closeFlagBoard }, "Close")),
    el("label", { class: "help-filter" }, "Show", select),
    items.length ? el("ul", { class: "flag-list" }, ...items)
      : el("p", { class: "empty" }, filter === "OPEN" ? "Nothing waiting for review." : "No flags here."),
    pager(flags.page, (next) => openFlagBoard(filter, next)));
}

let reviewingFlag = null;

function openFlagReview(flag, outcome) {
  reviewingFlag = { flag, outcome };
  const form = $("flag-review-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  const who = flag.customerName ?? `customer ${flag.customerId}`;
  $("flag-review-title").textContent = outcome === "FRAUD" ? "Mark as fraud" : "Mark as looking fine";
  $("flag-review-message").textContent = outcome === "FRAUD"
    ? `The ${moneyFormat.format(flag.amount)} transfer by ${who} will be recorded as fraud. Freeze their cards and help them change their password as needed; this only records it.`
    : `The ${moneyFormat.format(flag.amount)} transfer by ${who} will be recorded as fine.`;
  form.querySelector('[type="submit"]').textContent = outcome === "FRAUD" ? "Mark as fraud" : "Looks fine";
  form.querySelector('[type="submit"]').classList.toggle("danger", outcome === "FRAUD");
  $("flag-review-dialog").showModal();
}

/* ---------- Disputes: payments a customer reports ---------- */

const DISPUTE_FILTERS = { OPEN: "Waiting for a decision", REFUNDED: "Refunded", REJECTED: "Not refunded", ALL: "All" };
const DISPUTE_REASONS = {
  NOT_ME: "It wasn't me",
  WRONG_AMOUNT: "The amount is wrong",
  NOT_RECEIVED: "What I paid for never arrived",
  PAID_TWICE: "I was charged twice",
  OTHER: "Something else",
};
const DISPUTE_DAYS = 120;

async function fetchDisputes(customerId) {
  try {
    return (await api(`/api/disputes?customerId=${customerId}&size=100`)).content;
  } catch {
    // The rest of the customer's page still works without them.
    return [];
  }
}

function disputeBadge(dispute) {
  if (dispute.status === "REFUNDED") return el("span", { class: "badge badge-money" }, "Refunded");
  if (dispute.status === "REJECTED") return el("span", { class: "badge badge-off" }, "Not refunded");
  return el("span", { class: "badge badge-security" }, "Being looked into");
}

const disputeWhat = (dispute) => dispute.kind === "CARD"
  ? `${dispute.merchant}, card ending ${dispute.cardEnding}`
  : `Transfer from ${dispute.accountNumber} to ${dispute.toAccountNumber}`;

/** Beside a payment: how its report is going, or for the customer a button to report it. */
function reportButton(kind, entry, label) {
  const reported = state.disputes.find((dispute) => dispute.kind === kind && dispute.transactionId === entry.id);
  if (reported) return el("span", { class: "entry-action" }, disputeBadge(reported));
  const tooOld = Date.now() - new Date(entry.createdAt).getTime() > DISPUTE_DAYS * 86_400_000;
  if (isStaff() || tooOld) return null;
  return el("button", {
    type: "button",
    class: "link-button entry-action",
    "aria-label": `Report a problem with ${label}, ${moneyFormat.format(entry.amount)}`,
    onclick: () => openDisputeDialog(kind, entry, label),
  }, "Report a problem");
}

let reportingPayment = null;

function openDisputeDialog(kind, entry, label) {
  reportingPayment = { kind, entry };
  const form = $("dispute-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  $("dispute-message").textContent = `${label}: ${moneyFormat.format(entry.amount)} on ${dateFormat.format(new Date(entry.createdAt))}.`;
  $("dispute-dialog").showModal();
}

/** What the customer has reported; left out when there is nothing. */
function disputesSection() {
  if (!state.disputes.length) return [];
  return [
    el("div", { class: "panel-head spaced-top" }, el("h3", {}, "Reported payments")),
    el("ul", { class: "flag-list" }, ...state.disputes.map((dispute) => el("li", { class: "flag-item" },
      el("div", { class: "flag-main" },
        el("span", {}, disputeWhat(dispute)),
        el("span", { class: "money" }, moneyFormat.format(dispute.amount)),
        disputeBadge(dispute)),
      el("small", { class: "muted block" },
        `${DISPUTE_REASONS[dispute.reason] ?? dispute.reason} · reported ${dateFormat.format(new Date(dispute.createdAt))}`),
      dispute.answer ? el("p", {}, `The bank's answer: ${dispute.answer}`) : null))),
  ];
}

async function openDisputeBoard(filter = state.disputeBoard?.filter ?? "OPEN", page = 0) {
  Object.assign(state, {
    findAccount: false, audit: null, help: null, loanBoard: null, flagBoard: null, dashboard: null, report: null,
  });
  const version = ++selectionVersion;
  const status = filter === "ALL" ? "" : `&status=${filter}`;
  let disputes = { content: [], page: null };
  let failure = null;
  try {
    disputes = await api(`/api/disputes?page=${page}&size=${HELP_PAGE_SIZE}${status}`);
  } catch (error) {
    failure = error.message;
  }
  if (version !== selectionVersion) return;
  Object.assign(state, {
    disputeBoard: { filter, disputes }, customer: null, account: null, loan: null, detailError: failure,
  });
  renderCustomers();
  renderDetail();
}

function closeDisputeBoard() {
  selectionVersion++;
  state.disputeBoard = null;
  state.detailError = null;
  renderDetail();
}

function disputeBoardPanel() {
  const { filter, disputes } = state.disputeBoard;
  const select = el("select", { name: "filter", "aria-label": "Which disputes" },
    ...Object.entries(DISPUTE_FILTERS).map(([value, label]) => el("option", { value }, label)));
  select.value = filter;
  select.addEventListener("change", () => openDisputeBoard(select.value));
  const items = disputes.content.map((dispute) => el("li", { class: "flag-item" },
    el("div", { class: "flag-main" },
      el("button", { type: "button", class: "link-button", onclick: () => selectCustomer(dispute.customerId) },
        dispute.customerName ?? `Customer ${dispute.customerId}`),
      el("span", { class: "money" }, moneyFormat.format(dispute.amount)),
      disputeBadge(dispute)),
    el("small", { class: "muted block" },
      `${disputeWhat(dispute)} · paid ${dateFormat.format(new Date(dispute.paidAt))} · reported ${dateFormat.format(new Date(dispute.createdAt))}`),
    el("div", { class: "flag-reasons" }, el("span", { class: "badge badge-off" }, DISPUTE_REASONS[dispute.reason] ?? dispute.reason)),
    dispute.details ? el("p", {}, `“${dispute.details}”`) : null,
    dispute.answer ? el("small", { class: "muted block" }, `Answer: ${dispute.answer}`) : null,
    dispute.status === "OPEN"
      ? el("div", { class: "button-row manager-only" },
          el("button", { type: "button", onclick: () => openDisputeDecision(dispute, "REFUNDED") }, "Refund"),
          el("button", { type: "button", class: "danger", onclick: () => openDisputeDecision(dispute, "REJECTED") }, "Don't refund"))
      : null));
  return el("div", { class: "panel" },
    el("div", { class: "panel-head" },
      el("div", {},
        el("h2", {}, "Disputes"),
        el("p", { class: "muted" }, "Payments customers reported. The bank pays refunds; nothing is taken back from whoever received the money.")),
      el("button", { type: "button", onclick: closeDisputeBoard }, "Close")),
    el("label", { class: "help-filter" }, "Show", select),
    items.length ? el("ul", { class: "flag-list" }, ...items)
      : el("p", { class: "empty" }, filter === "OPEN" ? "Nothing waiting for a decision." : "No disputes here."),
    pager(disputes.page, (next) => openDisputeBoard(filter, next)));
}

let decidingDispute = null;

function openDisputeDecision(dispute, outcome) {
  decidingDispute = { dispute, outcome };
  const refund = outcome === "REFUNDED";
  const form = $("dispute-decision-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  const who = dispute.customerName ?? `customer ${dispute.customerId}`;
  $("dispute-decision-title").textContent = refund ? "Refund this payment" : "Don't refund this payment";
  $("dispute-decision-message").textContent = refund
    ? `${moneyFormat.format(dispute.amount)} goes back to ${who} now${dispute.kind === "CARD" ? ", off what is owed on the card first" : ""}. This can't be undone.`
    : `${who} will be told that the ${moneyFormat.format(dispute.amount)} is not refunded, with your answer. This can't be undone.`;
  $("dispute-answer-label").textContent = refund ? "Message to the customer (optional)" : "Why not? The customer will read this";
  const submit = form.querySelector('[type="submit"]');
  submit.textContent = refund ? "Refund" : "Don't refund";
  submit.classList.toggle("danger", !refund);
  $("dispute-decision-dialog").showModal();
}

/* ---------- Credit cards ---------- */

const CARD_PAGE_SIZE = 10;

/** A card is valid to the end of its month, shown the way cards print it: MM/YY. */
const cardExpiry = (isoDate) => `${isoDate.slice(5, 7)}/${isoDate.slice(2, 4)}`;

function cardStatusBadge(card) {
  if (card.status === "FROZEN") return el("span", { class: "badge badge-security" }, "Frozen");
  if (card.status === "CLOSED") return el("span", { class: "badge badge-off" }, "Closed");
  return el("span", { class: "badge badge-money" }, "Active");
}

async function fetchCards(customerId) {
  try {
    return await api(`/api/cards?customerId=${customerId}`);
  } catch {
    // The rest of the customer's page still works without cards.
    return [];
  }
}

async function selectCard(id, page = 0) {
  const version = ++selectionVersion;
  try {
    const [card, transactions, statements, replacements, cashback, controls] = await Promise.all([
      api(`/api/cards/${id}`),
      api(`/api/cards/${id}/transactions?page=${page}&size=${CARD_PAGE_SIZE}`),
      api(`/api/cards/${id}/statements?size=12`).then((result) => result.content, () => []),
      api(`/api/cards/${id}/replacements`).catch(() => []),
      api(`/api/cards/${id}/cashback`).catch(() => null),
      api(`/api/cards/${id}/controls`).catch(() => null),
    ]);
    if (version !== selectionVersion) return;
    state.card = card;
    state.cardTransactions = transactions;
    state.cardStatements = statements;
    state.cardReplacements = replacements;
    state.cashback = cashback; // null: it could not be loaded
    state.cardControls = controls; // null: they could not be loaded
    state.account = null;
    state.loan = null;
    state.cards = state.cards.map((existing) => (existing.id === card.id ? card : existing));
    state.detailError = null;
  } catch (error) {
    if (version !== selectionVersion) return;
    state.detailError = error.message;
  }
  renderDetail();
}

/** After a card changes, what is owed and perhaps an account's balance change too. */
async function refreshAfterCardChange(card) {
  const [accounts, cards] = await Promise.all([fetchAllAccounts(card.customerId), fetchCards(card.customerId)]);
  state.accounts = accounts;
  state.cards = cards;
  await selectCard(card.id);
}

/** After freezing from the list: the list changes, and the open card's page too if it is one of them. */
async function refreshCardsInPlace() {
  state.cards = await fetchCards(state.customer.id);
  if (state.card && state.cards.some((card) => card.id === state.card.id)) {
    await selectCard(state.card.id);
  } else {
    renderDetail();
  }
}

async function freezeFromList(button, card) {
  const action = card.status === "FROZEN" ? "unfreeze" : "freeze";
  button.disabled = true;
  try {
    await api(`/api/cards/${card.id}/${action}`, { method: "POST" });
    toast(action === "freeze" ? `Card ending ${card.lastFour} frozen. Purchases will be refused.` : `Card ending ${card.lastFour} unfrozen.`);
    await refreshCardsInPlace();
  } catch (error) {
    button.disabled = false;
    toast(error.message, "error");
  }
}

async function freezeAllCards(button) {
  button.disabled = true;
  try {
    const query = isStaff() ? `?customerId=${state.customer.id}` : "";
    await api(`/api/cards/freeze-all${query}`, { method: "POST" });
    toast("All cards frozen. Purchases will be refused until you unfreeze them.");
    await refreshCardsInPlace();
  } catch (error) {
    button.disabled = false;
    toast(error.message, "error");
  }
}

function closeCard() {
  selectionVersion++;
  state.card = null;
  state.detailError = null;
  renderDetail();
}

/* ---------- Saved payees ---------- */

async function fetchPayees(customerId) {
  try {
    return await api(`/api/payees?customerId=${customerId}`);
  } catch {
    // The rest of the customer's page still works without them.
    return [];
  }
}

async function refreshPayees() {
  state.payees = await fetchPayees(state.customer.id);
  renderCustomers();
  renderDetail();
}

/**
 * A list of the customer's saved payees that fills in the account number field, or nothing when there
 * are none. The account being paid from is left out.
 */
function payeePicker(numberInput, excludeNumber = null) {
  const choices = state.payees.filter((payee) => payee.accountNumber !== excludeNumber);
  if (!choices.length) return null;
  const select = el("select", { "aria-label": "Saved payee" },
    el("option", { value: "" }, "Type a number…"),
    ...choices.map((payee) => el("option", { value: payee.accountNumber }, `${payee.name} (${payee.accountNumber})`)));
  select.onchange = () => {
    if (select.value) numberInput.value = select.value;
  };
  numberInput.addEventListener("input", () => {
    if (numberInput.value !== select.value) select.value = "";
  });
  return el("label", {}, "Payee", select);
}

function payeeNameOf(accountNumber) {
  return state.payees.find((payee) => payee.accountNumber === accountNumber)?.name;
}

function payeesSection() {
  const rows = state.payees.map((payee) => el("tr", {},
    el("td", {}, payee.name),
    el("td", { class: "number" }, payee.accountNumber),
    el("td", { class: "right" }, el("button", { type: "button", onclick: () => confirmRemovePayee(payee) }, "Remove"))));
  return [
    el("div", { class: "panel-head spaced-top" },
      el("h3", {}, "Saved payees"),
      el("button", { type: "button", onclick: openPayeeDialog }, "Add payee")),
    rows.length
      ? el("div", { class: "table-wrap" }, el("table", {},
          el("thead", {}, el("tr", {},
            el("th", { scope: "col" }, "Name"),
            el("th", { scope: "col" }, "Account number"),
            el("th", { scope: "col", class: "right" }, ""))),
          el("tbody", {}, ...rows)))
      : el("p", { class: "empty" }, "No saved payees. Save the accounts you pay often, then pick them by name when you transfer."),
  ];
}

function openPayeeDialog() {
  const form = $("payee-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  $("payee-dialog").showModal();
}

function confirmRemovePayee(payee) {
  openConfirm("Remove this payee?",
    `${payee.name} (${payee.accountNumber}) will be removed from the saved payees. Scheduled payments to this account are not changed.`,
    async () => {
      await api(`/api/payees/${payee.id}`, { method: "DELETE" });
      toast("Payee removed.");
      await refreshPayees();
    }, "Remove");
}

/* ---------- Scheduled payments ---------- */

async function fetchScheduled(customerId) {
  try {
    return await api(`/api/scheduled-payments?customerId=${customerId}`);
  } catch {
    // The rest of the customer's page still works without them.
    return [];
  }
}

async function refreshScheduled() {
  state.scheduled = await fetchScheduled(state.customer.id);
  renderCustomers();
}

/* ---------- Money requests ---------- */

async function fetchMoneyRequests(customerId) {
  try {
    return await api(`/api/money-requests?customerId=${customerId}`);
  } catch {
    // The rest of the customer's page still works without them.
    return { received: [], sent: [] };
  }
}

/** Paying one changes balances too. */
async function refreshMoneyRequests({ withAccounts = false } = {}) {
  const [requests, accounts] = await Promise.all([
    fetchMoneyRequests(state.customer.id),
    withAccounts ? fetchAllAccounts(state.customer.id) : Promise.resolve(state.accounts),
  ]);
  state.moneyRequests = requests;
  state.accounts = accounts;
  renderDetail();
}

const REQUEST_STATUS = {
  REQUESTED: ["badge-security", "Waiting"],
  PAID: ["badge-money", "Paid"],
  DECLINED: ["badge-danger", "Declined"],
  CANCELLED: ["badge-off", "Cancelled"],
  EXPIRED: ["badge-off", "Expired"],
};

function requestStatusBadge(request) {
  const [style, label] = REQUEST_STATUS[request.status] ?? ["badge-off", request.status];
  return el("span", { class: `badge ${style}` }, label);
}

const requestDay = (instant) => dayFormat.format(new Date(instant));

function moneyRequestsSection() {
  const { received, sent } = state.moneyRequests;
  const canAct = !isStaff();
  const receivedRows = received.map((request) => el("tr", {},
    el("td", {}, el("span", {}, request.requesterName ?? "Another customer"),
      request.note ? el("small", { class: "muted block" }, request.note) : null),
    el("td", { class: "right number" }, moneyFormat.format(request.amount)),
    el("td", {}, requestStatusBadge(request),
      el("small", { class: "muted block" }, request.status === "REQUESTED"
        ? `Asked ${requestDay(request.createdAt)}, expires ${requestDay(request.expiresAt)}`
        : `Asked ${requestDay(request.createdAt)}`)),
    el("td", { class: "right" }, canAct && request.status === "REQUESTED"
      ? el("div", { class: "button-row" },
          el("button", { type: "button", class: "primary", onclick: () => openPayRequest(request) }, "Pay"),
          el("button", { type: "button", onclick: () => confirmDeclineRequest(request) }, "Decline"))
      : null)));
  const sentRows = sent.map((request) => el("tr", {},
    el("td", {}, request.askedAddress ? el("span", {}, request.askedAddress)
      : payeeNameOf(request.askedAccountNumber)
        ? el("span", {}, `${payeeNameOf(request.askedAccountNumber)} `, el("small", { class: "number muted" }, request.askedAccountNumber))
        : el("span", {}, "Account ", el("span", { class: "number" }, request.askedAccountNumber)),
      el("small", { class: "muted block" },
        request.splitId ? `Split bill · ${splitProgress(sent, request.splitId)}` : null,
        request.splitId && request.note ? " · " : null,
        request.note ?? (request.splitId ? null : `Into ${request.toAccountNumber}`))),
    el("td", { class: "right number" }, moneyFormat.format(request.amount)),
    el("td", {}, requestStatusBadge(request),
      el("small", { class: "muted block" }, `Asked ${requestDay(request.createdAt)}`)),
    el("td", { class: "right" }, canAct && request.status === "REQUESTED"
      ? el("button", { type: "button", onclick: () => confirmCancelRequest(request) }, "Cancel")
      : null)));
  const table = (first, rows) => el("div", { class: "table-wrap" }, el("table", {},
    el("thead", {}, el("tr", {},
      el("th", { scope: "col" }, first),
      el("th", { scope: "col", class: "right" }, "Amount"),
      el("th", { scope: "col" }, "Status"),
      el("th", { scope: "col", class: "right" }, ""))),
    el("tbody", {}, ...rows)));
  return [
    el("div", { class: "panel-head spaced-top" },
      el("h3", {}, "Money requests"),
      canAct && state.accounts.length
        ? el("div", { class: "button-row" },
            el("button", { type: "button", onclick: openSplitDialog }, "Split a bill"),
            el("button", { type: "button", onclick: openRequestDialog }, "Request money"))
        : null),
    receivedRows.length ? el("h4", { class: "subhead" }, "Asked of you") : null,
    receivedRows.length ? table("From", receivedRows) : null,
    sentRows.length ? el("h4", { class: "subhead" }, "You asked") : null,
    sentRows.length ? table("Asked", sentRows) : null,
    receivedRows.length || sentRows.length ? null
      : el("p", { class: "empty" }, isStaff() ? "No money requests." : "No money requests. Ask another customer to pay you with Request money."),
  ];
}

/** "1 of 3 paid" for the requests of one bill split. */
function splitProgress(sent, splitId) {
  const parts = sent.filter((request) => request.splitId === splitId);
  return `${parts.filter((request) => request.status === "PAID").length} of ${parts.length} paid`;
}

const MAX_SPLIT_PEOPLE = 10;

function openSplitDialog() {
  const form = $("split-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  form.elements.toAccountId.replaceChildren(...state.accounts.map((account) =>
    el("option", { value: account.id }, `${accountName(account)} ${account.accountNumber}`)));
  $("split-payees").replaceChildren(...state.payees.map((payee) =>
    el("option", { value: payee.accountNumber }, payee.name)));
  $("split-people").replaceChildren();
  addSplitPerson();
  addSplitPerson();
  updateSplitPreview();
  $("split-dialog").showModal();
}

function addSplitPerson() {
  const list = $("split-people");
  if (list.children.length >= MAX_SPLIT_PEOPLE) return;
  const index = list.children.length + 1;
  const input = el("input", {
    name: "person", autocomplete: "off", autocapitalize: "none", maxlength: "25", placeholder: "12 digits or name@bank",
    list: "split-payees", "aria-label": `Person ${index}'s account number or payment name`,
  });
  input.addEventListener("input", updateSplitPreview);
  const remove = el("button", { type: "button", "aria-label": `Remove person ${index}`, onclick: () => {
    row.remove();
    updateSplitPreview();
  } }, "Remove");
  const row = el("div", { class: "split-person" }, input, remove);
  list.append(row);
  $("split-add").disabled = list.children.length >= MAX_SPLIT_PEOPLE;
}

function splitNumbers() {
  return [...$("split-people").querySelectorAll("input")].map((input) => input.value.replace(/[\s-]/g, "")).filter(Boolean);
}

/** Works out the shares the way the bank does: whole cents, odd cents on the asker or the first people. */
function updateSplitPreview() {
  const form = $("split-form");
  $("split-add").disabled = $("split-people").children.length >= MAX_SPLIT_PEOPLE;
  const cents = Math.round(Number(form.elements.total.value.trim().replace(/,/g, "")) * 100);
  const others = splitNumbers().length;
  const includeMe = form.elements.includeMe.checked;
  const people = others + (includeMe ? 1 : 0);
  const preview = $("split-preview");
  if (!Number.isFinite(cents) || cents <= 0 || others === 0) {
    preview.textContent = "Enter the total and at least one person to see each share.";
    return;
  }
  const base = Math.floor(cents / people);
  const odd = cents - base * people;
  if (base === 0) {
    preview.textContent = "That total is too small to split between this many people.";
    return;
  }
  const money = (value) => moneyFormat.format(value / 100);
  preview.textContent = includeMe
    ? `Each person is asked for ${money(base)}. Your own share is ${money(base + odd)}.`
    : odd === 0 ? `Each person is asked for ${money(base)}.`
      : `${odd} ${odd === 1 ? "person is" : "people are"} asked for ${money(base + 1)}, the rest for ${money(base)}.`;
}

function openRequestDialog() {
  const form = $("request-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  form.elements.toAccountId.replaceChildren(...state.accounts.map((account) =>
    el("option", { value: account.id }, `${accountName(account)} ${account.accountNumber}`)));
  const picker = payeePicker(form.elements.fromAccountNumber);
  $("request-payee").replaceChildren(...(picker ? [picker] : []));
  $("request-dialog").showModal();
}

let payingRequest = null;

function openPayRequest(request) {
  payingRequest = request;
  const form = $("pay-request-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  form.elements.fromAccountId.replaceChildren(...state.accounts.map((account) =>
    el("option", { value: account.id }, `${accountName(account)} ${account.accountNumber} (${moneyFormat.format(account.balance)})`)));
  $("pay-request-message").textContent =
    `Pay ${moneyFormat.format(request.amount)} to ${request.requesterName ?? "the customer who asked"}`
    + `${request.note ? ` for “${request.note}”` : ""}? It is sent as a transfer and counts towards your daily transfer limit.`;
  $("pay-request-dialog").showModal();
}

function confirmDeclineRequest(request) {
  openConfirm("Decline this request?",
    `${request.requesterName ?? "The customer who asked"} will be told you declined to pay ${moneyFormat.format(request.amount)}. No money is sent.`,
    async () => {
      await api(`/api/money-requests/${request.id}/decline`, { method: "POST" });
      toast("Request declined.");
      await refreshMoneyRequests();
    }, "Decline");
}

function confirmCancelRequest(request) {
  openConfirm("Cancel this request?",
    `Your request for ${moneyFormat.format(request.amount)} will be withdrawn and can no longer be paid.`,
    async () => {
      await api(`/api/money-requests/${request.id}/cancel`, { method: "POST" });
      toast("Request cancelled.");
      await refreshMoneyRequests();
    }, "Cancel request");
}

const ordinal = (day) => `${day}${[11, 12, 13].includes(day) ? "th" : ({ 1: "st", 2: "nd", 3: "rd" }[day % 10] ?? "th")}`;

function scheduledSection() {
  const active = state.scheduled.filter((payment) => payment.status === "ACTIVE");
  const rows = active.map((payment) => el("tr", {},
    el("td", {}, payeeNameOf(payment.toAccountNumber)
        ? el("span", {}, `${payeeNameOf(payment.toAccountNumber)} `, el("small", { class: "number muted" }, payment.toAccountNumber))
        : el("span", { class: "number" }, payment.toAccountNumber),
      el("small", { class: "muted block" }, payment.reference ?? `from ${payment.fromAccountNumber ?? "an account"}`)),
    el("td", { class: "right number" }, moneyFormat.format(payment.amount)),
    el("td", {}, `${ordinal(payment.dayOfMonth)} of each month`,
      el("small", { class: "muted block" }, `Next: ${formatDay(payment.nextPaymentOn)}`)),
    el("td", {}, payment.problem
      ? el("span", { class: "badge badge-danger", title: payment.problem }, "Not sent")
      : payment.lastSentOn
        ? el("span", { class: "badge badge-money" }, `Sent ${formatDay(payment.lastSentOn)}`)
        : el("span", { class: "badge badge-off" }, "Not sent yet"),
      payment.problem ? el("small", { class: "muted block" }, payment.problem) : null),
    el("td", { class: "right" }, el("button", { type: "button", onclick: () => confirmCancelScheduled(payment) }, "Cancel"))));
  return [
    el("div", { class: "panel-head spaced-top" },
      el("h3", {}, "Scheduled payments"),
      state.accounts.length ? el("button", { type: "button", onclick: openScheduledDialog }, "Set up payment") : null),
    rows.length
      ? el("div", { class: "table-wrap" }, el("table", {},
          el("thead", {}, el("tr", {},
            el("th", { scope: "col" }, "Pay to"),
            el("th", { scope: "col", class: "right" }, "Amount"),
            el("th", { scope: "col" }, "When"),
            el("th", { scope: "col" }, "Last payment"),
            el("th", { scope: "col", class: "right" }, ""))),
          el("tbody", {}, ...rows)))
      : el("p", { class: "empty" }, "No monthly payments set up. They are sent automatically on the day you choose."),
  ];
}

/**
 * prefill is { account, found } when a regular payment is being turned into a scheduled one. Used as a click
 * handler too, so anything without found (such as the click event) means an empty form.
 */
function openScheduledDialog(prefill = null) {
  const form = $("scheduled-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  form.elements.fromAccountId.replaceChildren(...state.accounts.map((account) =>
    el("option", { value: account.id }, `${accountName(account)} ${account.accountNumber} (${moneyFormat.format(account.balance)})`)));
  const picker = payeePicker(form.elements.toAccountNumber);
  $("scheduled-payee").replaceChildren(...(picker ? [picker] : []));
  if (prefill?.found) {
    const { account, found } = prefill;
    form.elements.fromAccountId.value = String(account.id);
    form.elements.toAccountNumber.value = found.toAccountNumber;
    form.elements.amount.value = found.typicalAmount;
    form.elements.dayOfMonth.value = String(Math.min(28, Number(found.lastPaidOn.slice(8, 10))));
  }
  $("scheduled-dialog-message").textContent =
    "Sent every month on the day you choose, counting towards the daily transfer limit. If there isn't enough money it is tried again for three days, then that month is skipped.";
  $("scheduled-dialog").showModal();
}

function confirmCancelScheduled(payment) {
  openConfirm("Cancel this payment?",
    `${moneyFormat.format(payment.amount)} to ${payment.toAccountNumber} on the ${ordinal(payment.dayOfMonth)} of each month will no longer be sent.`,
    async () => {
      await api(`/api/scheduled-payments/${payment.id}/cancel`, { method: "POST" });
      toast("Scheduled payment cancelled.");
      await refreshScheduled();
    }, "Cancel payment");
}

function cardsSection() {
  const activeCount = state.cards.filter((card) => card.status === "ACTIVE").length;
  const items = state.cards.map((card) => el("li", { class: "card-row" },
    el("button", {
      type: "button",
      class: "account-button account-card",
      "aria-current": state.card?.id === card.id ? "true" : "false",
      onclick: () => selectCard(card.id),
    },
    el("span", { class: "account-name" },
      el("span", { class: "account-icon", "aria-hidden": "true" }, "▭"),
      el("span", {}, "Credit card", el("small", { class: "number muted" }, `•••• ${card.lastFour} · until ${cardExpiry(card.expiresOn)}`))),
    card.status === "ACTIVE"
      ? el("span", { class: "loan-owed" }, el("span", { class: "money" }, moneyFormat.format(card.owed)),
          el("small", { class: "muted" }, `owed of ${moneyFormat.format(card.creditLimit)}`))
      : cardStatusBadge(card)),
    // Right here as well as on the card's page, so a lost card takes one tap.
    card.status === "CLOSED" ? null : el("button", {
      type: "button",
      class: card.status === "FROZEN" ? "card-freeze" : "card-freeze danger",
      "aria-label": `${card.status === "FROZEN" ? "Unfreeze" : "Freeze"} card ending ${card.lastFour}`,
      onclick: (event) => freezeFromList(event.currentTarget, card),
    }, card.status === "FROZEN" ? "Unfreeze" : "Freeze")));
  return [
    el("div", { class: "panel-head spaced-top" },
      el("h3", {}, "Credit cards"),
      el("div", { class: "button-row" },
        // With one card its own Freeze button does the same.
        activeCount > 1 ? el("button", { type: "button", class: "danger", onclick: (event) => freezeAllCards(event.currentTarget) }, "Freeze all cards") : null,
        isStaff() ? el("button", { type: "button", class: "manager-only", onclick: openCardDialog }, "Issue card") : null)),
    items.length
      ? el("ul", { class: "account-list" }, ...items)
      : el("p", { class: "empty" }, isStaff() ? "This customer has no credit cards." : "You have no credit cards."),
  ];
}

function cardPanel() {
  const { card, cardTransactions } = state;
  const open = card.status !== "CLOSED";
  const owes = Number(card.owed) > 0;
  return el("div", { class: "panel" },
    el("div", { class: "panel-head" },
      el("div", {},
        el("h2", {}, "Credit card"),
        el("p", { class: "muted" }, cardStatusBadge(card))),
      el("div", { class: "button-row" },
        open ? el("button", { type: "button", onclick: () => toggleFreeze(card) }, card.status === "FROZEN" ? "Unfreeze" : "Freeze") : null,
        open ? el("button", { type: "button", onclick: () => openReplaceCard(card) }, "Lost or stolen?") : null,
        isStaff() && open ? el("button", { type: "button", class: "danger", onclick: () => confirmCloseCard(card) }, "Close card") : null,
        el("button", { type: "button", onclick: closeCard }, "Close"))),
    el("div", { class: `credit-card${card.status === "ACTIVE" ? "" : " credit-card-off"}` },
      el("div", { class: "credit-card-top" },
        el("span", { class: "credit-card-brand" }, "Banking"),
        el("span", { class: "credit-card-chip", "aria-hidden": "true" })),
      el("p", { class: "credit-card-number number", "aria-label": `Card ending ${card.lastFour}` }, `•••• •••• •••• ${card.lastFour}`),
      el("div", { class: "credit-card-bottom" },
        el("span", {}, el("small", {}, "Valid until"), cardExpiry(card.expiresOn)),
        el("span", {}, el("small", {}, "Available"), el("span", { class: "money" }, moneyFormat.format(card.available))))),
    card.status === "FROZEN"
      ? el("p", { class: "muted" }, "This card is frozen: purchases are refused until it is unfrozen. You can still pay it.") : null,
    replacedNumbersLine(state.cardReplacements),
    el("dl", { class: "facts" },
      loanFact("Spending limit", el("span", { class: "money" }, moneyFormat.format(card.creditLimit))),
      loanFact("Owed", el("span", { class: "money" }, moneyFormat.format(card.owed))),
      loanFact("Available", el("span", { class: "money" }, moneyFormat.format(card.available)))),
    cashbackSection(card, state.cashback),
    open ? cardControlsSection(card, state.cardControls) : null,
    open && owes ? cardPaymentForm(card) : null,
    isStaff() && card.status === "ACTIVE" ? cardPurchaseForm(card) : null,
    isStaff() && open ? cardLimitForm(card) : null,
    el("h3", { class: "spaced-top" }, "Statements"),
    open ? el("p", { class: "muted" }, `Next statement on ${formatDay(card.nextStatementOn)}. Pay a statement in full by its due date and no interest is added.`) : null,
    cardStatementTable(card, state.cardStatements),
    el("h3", { class: "spaced-top" }, "Card activity"),
    cardTransactionTable(cardTransactions),
    pager(cardTransactions.page, (next) => selectCard(card.id, next)));
}

/** What the card has earned back, and the account it is paid into. */
function cashbackSection(card, cashback) {
  if (!cashback) return null; // Could not be loaded; the rest of the page still works.
  const rate = Number(cashback.percent);
  const waiting = Number(cashback.waiting) > 0;
  if (rate <= 0 && !waiting && Number(cashback.paidTotal) <= 0) return null;
  const own = state.accounts.filter((account) => account.customerId === card.customerId);
  let picker = null;
  if (card.status !== "CLOSED" && own.length) {
    const select = el("select", { name: "cashbackAccount" },
      ...own.map((account) => el("option", { value: account.id }, `${accountName(account)} ${account.accountNumber}`)));
    select.value = String(cashback.accountId);
    select.addEventListener("change", async () => {
      select.disabled = true;
      try {
        state.cashback = await api(`/api/cards/${card.id}/cashback`, { method: "PUT", body: { accountId: Number(select.value) } });
        toast("Cashback will be paid into that account.");
      } catch (error) {
        toast(error.message, "error");
      }
      if (state.card?.id === card.id) renderDetail();
    });
    picker = el("label", {}, "Pay it into", select);
  }
  return el("div", { class: "goal" },
    el("h3", {}, "Cashback"),
    el("p", { class: "goal-amounts" },
      el("span", { class: "money" }, moneyFormat.format(cashback.waiting)), " earned, not paid yet"),
    el("p", { class: "muted" },
      `${rate > 0 ? `This card earns ${rate}% back on purchases. ` : ""}Each month's cashback is paid on the 1st of the next month`
      + `${waiting && !cashback.accountNumber ? ", once there is an account to pay it into" : ""}. `
      + `Paid so far: ${moneyFormat.format(cashback.paidTotal)}.`),
    picker);
}

/** Runs one of the card's actions, showing a failure under its form. */
async function cardAction(button, error, path, options, message) {
  button.disabled = true;
  error.textContent = "";
  try {
    const card = await api(path, options);
    if (approvalAsked(card)) {
      button.disabled = false;
      return;
    }
    toast(message);
    await refreshAfterCardChange(card);
    return;
  } catch (failure) {
    const fields = Object.values(failure.fieldErrors);
    error.textContent = fields.length ? fields.join(" ") : failure.message;
  }
  button.disabled = false;
}

async function toggleFreeze(card) {
  const action = card.status === "FROZEN" ? "unfreeze" : "freeze";
  try {
    const updated = await api(`/api/cards/${card.id}/${action}`, { method: "POST" });
    toast(action === "freeze" ? "Card frozen. Purchases will be refused." : "Card unfrozen.");
    await refreshAfterCardChange(updated);
  } catch (error) {
    state.detailError = error.message;
    renderDetail();
  }
}

const REPLACE_REASONS = { LOST: "lost", STOLEN: "stolen", DAMAGED: "damaged" };

/** "Replaces the card ending 1234 (lost on 5 Dec 2026)." The numbers this card used to have, if any. */
function replacedNumbersLine(replacements) {
  if (!replacements?.length) return null;
  const parts = replacements.map((replacement) =>
    `${replacement.oldLastFour} (${REPLACE_REASONS[replacement.reason] ?? "replaced"} on ${dayFormat.format(new Date(replacement.replacedAt))})`);
  return el("p", { class: "muted" },
    `Replaces the card${parts.length === 1 ? "" : "s"} ending ${parts.join(", ")}. ${parts.length === 1 ? "That number" : "Those numbers"} can never be used again.`);
}

let replacingCard = null;

function openReplaceCard(card) {
  replacingCard = card;
  const form = $("replace-card-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  $("replace-card-message").textContent =
    `The card ending ${card.lastFour} will stop working straight away and for good, and a new card with a new number takes its place.`
    + (card.status === "FROZEN" ? " The new card starts unfrozen." : "");
  $("replace-card-dialog").showModal();
}

function confirmCloseCard(card) {
  openConfirm("Close card", `Close the card ending ${card.lastFour}? It can't be used again.`, async () => {
    const updated = await api(`/api/cards/${card.id}/close`, { method: "POST" });
    toast("Card closed.");
    await refreshAfterCardChange(updated);
  }, "Close card");
}

function cardPaymentForm(card) {
  const from = el("select", { name: "fromAccountId", "aria-label": "Pay from" },
    ...state.accounts.map((account) => el("option", { value: account.id },
      `${accountName(account)} ${account.accountNumber} (${moneyFormat.format(account.balance)})`)));
  const amount = el("input", { name: "amount", inputmode: "decimal", autocomplete: "off", placeholder: "0.00", "aria-label": "Amount" });
  const error = el("span", { class: "field-error", role: "alert" });
  const pay = el("button", { type: "submit", class: "primary" }, "Pay");
  const payAll = el("button", { type: "button" }, `Pay all ${moneyFormat.format(card.owed)}`);

  const submit = (value) => {
    if (!AMOUNT_PATTERN.test(value) || Number(value) <= 0) {
      error.textContent = "Enter an amount above zero, with at most 2 decimals.";
      return;
    }
    cardAction(pay, error, `/api/cards/${card.id}/payments`, {
      method: "POST",
      body: { fromAccountId: Number(from.value), amount: value },
    }, "Card payment made.");
  };
  payAll.onclick = () => submit(String(card.owed));

  return el("div", {},
    el("h3", { class: "spaced-top" }, "Pay the card"),
    state.accounts.length
      ? el("form", { class: "money-form", novalidate: "", onsubmit: (event) => { event.preventDefault(); submit(amount.value.trim()); } },
          el("label", {}, "From account", from), el("label", {}, "Amount", amount), pay, payAll)
      : el("p", { class: "empty" }, "There is no account to pay from."),
    error);
}

function cardPurchaseForm(card) {
  const amount = el("input", { name: "amount", inputmode: "decimal", autocomplete: "off", placeholder: "0.00", "aria-label": "Amount" });
  const merchant = el("input", { name: "merchant", maxlength: "100", autocomplete: "off", placeholder: "Shop name", "aria-label": "Shop" });
  const channel = el("select", { name: "channel" },
    el("option", { value: "IN_STORE" }, "In store"), el("option", { value: "CONTACTLESS" }, "Contactless"),
    el("option", { value: "ONLINE" }, "Online"));
  const abroad = el("input", { type: "checkbox", name: "international" });
  const error = el("span", { class: "field-error", role: "alert" });
  const record = el("button", { type: "submit" }, "Record purchase");
  return el("div", {},
    el("h3", { class: "spaced-top" }, "Record a purchase"),
    el("p", { class: "muted" }, "Stands in for a shop charging the card."),
    el("form", {
      class: "money-form",
      novalidate: "",
      onsubmit: (event) => {
        event.preventDefault();
        const value = amount.value.trim();
        if (!AMOUNT_PATTERN.test(value) || Number(value) <= 0) {
          error.textContent = "Enter an amount above zero, with at most 2 decimals.";
          return;
        }
        if (!merchant.value.trim()) {
          error.textContent = "Say where it was bought.";
          return;
        }
        cardAction(record, error, `/api/cards/${card.id}/purchases`, {
          method: "POST",
          body: { amount: value, merchant: merchant.value.trim(), channel: channel.value, international: abroad.checked },
        }, "Purchase recorded.");
      },
    }, el("label", {}, "Shop", merchant), el("label", {}, "Amount", amount), el("label", {}, "How", channel),
      el("label", { class: "checkbox-row" }, abroad, "Abroad"), record),
    error);
}

function cardLimitForm(card) {
  const limit = el("input", {
    name: "creditLimit", inputmode: "decimal", autocomplete: "off", value: String(card.creditLimit), "aria-label": "New limit",
  });
  const error = el("span", { class: "field-error", role: "alert" });
  const save = el("button", { type: "submit" }, "Change limit");
  return el("div", { class: "manager-only" },
    el("h3", { class: "spaced-top" }, "Spending limit"),
    el("form", {
      class: "money-form",
      novalidate: "",
      onsubmit: (event) => {
        event.preventDefault();
        const value = limit.value.trim();
        if (!AMOUNT_PATTERN.test(value) || Number(value) <= 0) {
          error.textContent = "Enter a limit above zero, with at most 2 decimals.";
          return;
        }
        cardAction(save, error, `/api/cards/${card.id}/limit`, { method: "PUT", body: { creditLimit: value } }, "Limit changed.");
      },
    }, el("label", {}, "New limit", limit), save),
    error);
}

/** Where a statement stands: paid in full, minimum paid, overdue, or still to pay. */
function statementBadge(statement, isLatest) {
  const paid = Number(statement.paidSince);
  if (Number(statement.balance) === 0) return el("span", { class: "badge badge-off" }, "Nothing owed");
  if (paid >= Number(statement.balance)) return el("span", { class: "badge badge-money" }, "Paid in full");
  if (paid >= Number(statement.minimumPayment)) return el("span", { class: "badge badge-money" }, "Minimum paid");
  const today = new Date().toISOString().slice(0, 10);
  if (statement.dueOn < today) return el("span", { class: "badge badge-danger" }, "Minimum overdue");
  return isLatest ? el("span", { class: "badge badge-security" }, `${moneyFormat.format(Number(statement.minimumPayment) - paid)} due`)
    : el("span", { class: "badge badge-off" }, "Not paid");
}

async function downloadCardStatement(button, card, statement) {
  button.disabled = true;
  try {
    await download(`/api/cards/${card.id}/statements/${statement.id}/pdf`,
      `card-${card.lastFour}-statement-${statement.periodEnd}.pdf`);
  } catch (failure) {
    toast(failure.message, "error");
  }
  button.disabled = false;
}

function cardStatementTable(card, statements) {
  if (!statements.length) return el("p", { class: "empty" }, "No statements yet. The first comes at the start of next month.");
  const rows = statements.map((statement, index) => el("tr", {},
    el("td", {}, `${formatDay(statement.periodStart)} – ${formatDay(statement.periodEnd)}`),
    el("td", { class: "right number" }, moneyFormat.format(statement.balance),
      Number(statement.interest) > 0 ? el("small", { class: "muted block" }, `incl. ${moneyFormat.format(statement.interest)} interest`) : null),
    el("td", { class: "right number" }, moneyFormat.format(statement.minimumPayment)),
    el("td", {}, formatDay(statement.dueOn)),
    el("td", {}, statementBadge(statement, index === 0)),
    el("td", { class: "right" }, el("button", { type: "button", onclick: (event) => downloadCardStatement(event.currentTarget, card, statement) }, "PDF"))));
  return el("div", { class: "table-wrap" }, el("table", {},
    el("thead", {}, el("tr", {},
      el("th", { scope: "col" }, "Period"),
      el("th", { scope: "col", class: "right" }, "Owed"),
      el("th", { scope: "col", class: "right" }, "Minimum"),
      el("th", { scope: "col" }, "Due by"),
      el("th", { scope: "col" }, "Status"),
      el("th", { scope: "col", class: "right" }, "Download"))),
    el("tbody", {}, ...rows)));
}

function cardTransactionTable(transactions) {
  const rows = transactions.content.map((entry) => {
    const isPayment = entry.type === "PAYMENT" || entry.type === "REFUND";
    const what = entry.type === "PAYMENT" ? `Payment from ${entry.accountNumber ?? "an account"}`
      : entry.type === "REFUND" ? "Refund of a disputed purchase"
        : entry.type === "INTEREST" ? "Interest" : entry.merchant;
    return el("tr", {},
      el("td", {}, dateFormat.format(new Date(entry.createdAt))),
      el("td", {}, el("span", { class: "txn" },
        el("span", { class: `txn-icon ${isPayment ? "txn-in" : "txn-out"}`, "aria-hidden": "true" }, isPayment ? "↓" : "↑"),
        what),
        entry.type === "PURCHASE" ? reportButton("CARD", entry, entry.merchant) : null),
      el("td", { class: `right number${isPayment ? " credit" : ""}` },
        `${isPayment ? "−" : "+"}${moneyFormat.format(entry.amount)}`),
      el("td", { class: "right number" }, moneyFormat.format(entry.owedAfter)));
  });
  if (!rows.length) return el("p", { class: "empty" }, "No purchases or payments yet.");
  return el("div", { class: "table-wrap" }, el("table", {},
    el("thead", {}, el("tr", {},
      el("th", { scope: "col" }, "Date"),
      el("th", { scope: "col" }, "What"),
      el("th", { scope: "col", class: "right" }, "Amount"),
      el("th", { scope: "col", class: "right" }, "Owed after"))),
    el("tbody", {}, ...rows)));
}

function openCardDialog() {
  const form = $("card-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  $("card-dialog-message").textContent = `A new credit card for ${state.customer.firstName} ${state.customer.lastName}.`;
  $("card-dialog").showModal();
}

/* ---------- Dialogs ---------- */

function showFormError(form, message) {
  const banner = form.querySelector("[data-form-error]");
  banner.textContent = message ?? "";
  banner.hidden = !message;
}

function clearFieldErrors(form) {
  form.querySelectorAll("[data-error-for]").forEach((node) => { node.textContent = ""; });
}

/** Runs a dialog's action, keeping the dialog open with the error if it fails. */
async function submitDialog(dialog, form, action) {
  const submit = form.querySelector('[type="submit"]');
  submit.disabled = true;
  showFormError(form, null);
  clearFieldErrors(form);
  try {
    await action();
    dialog.close();
  } catch (error) {
    const fields = Object.entries(error.fieldErrors ?? {});
    for (const [field, message] of fields) {
      const target = form.querySelector(`[data-error-for="${field}"]`);
      if (target) target.textContent = message;
    }
    if (fields.length === 0) showFormError(form, error.message);
  } finally {
    submit.disabled = false;
  }
}

let editingCustomerId = null;

function openCustomerDialog(customer = null) {
  const form = $("customer-form");
  editingCustomerId = customer?.id ?? null;
  $("customer-dialog-title").textContent = customer ? "Edit customer" : "New customer";
  form.elements.firstName.value = customer?.firstName ?? "";
  form.elements.lastName.value = customer?.lastName ?? "";
  form.elements.email.value = customer?.email ?? "";
  showFormError(form, null);
  clearFieldErrors(form);
  $("customer-dialog").showModal();
}

function openAccountDialog() {
  const form = $("account-form");
  form.reset();
  showFormError(form, null);
  $("account-dialog").showModal();
}

function openSetLoginDialog() {
  const form = $("set-login-form");
  form.reset();
  $("set-login-message").textContent =
    `${state.customer.firstName} will sign in as ${state.customer.email}. Use at least 12 characters and share it securely.`;
  showFormError(form, null);
  clearFieldErrors(form);
  $("set-login-dialog").showModal();
}

function openPasswordDialog() {
  const form = $("password-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  $("password-dialog").showModal();
}

let confirmAction = null;

function openConfirm(title, message, action, confirmLabel = "Delete") {
  $("confirm-title").textContent = title;
  $("confirm-form").querySelector('[type="submit"]').textContent = confirmLabel;
  $("confirm-message").textContent = message;
  showFormError($("confirm-form"), null);
  confirmAction = action;
  $("confirm-dialog").showModal();
}

function confirmDeleteCustomer() {
  const { customer, accounts } = state;
  if (accounts.length > 0) {
    // The API only reports a generic conflict here, so explain the actual rule first.
    state.detailError = "This customer still has accounts, so they cannot be deleted.";
    renderDetail();
    return;
  }
  openConfirm("Delete customer", `Delete ${customer.firstName} ${customer.lastName}? This cannot be undone.`, async () => {
    await api(`/api/customers/${customer.id}`, { method: "DELETE" });
    selectionVersion++;
    state.customer = null;
    state.account = null;
    state.detailError = null;
    await reloadCustomersAfterDelete();
    renderDetail();
    toast("Customer deleted.");
  });
}

function confirmDeleteAccount() {
  const { account } = state;
  openConfirm("Delete account", `Delete account ${account.accountNumber}? This cannot be undone.`, async () => {
    await api(`/api/accounts/${account.id}`, { method: "DELETE" });
    state.detailError = null;
    await selectCustomer(account.customerId);
    toast("Account deleted.");
  });
}

/* ---------- Signing in and out ---------- */

function showLogin(message = null) {
  selectionVersion++;
  resetState();
  document.querySelectorAll("dialog[open]").forEach((dialog) => dialog.close());
  $("detail").replaceChildren();
  $("customer-list").replaceChildren();
  $("customer-pager").replaceChildren();
  $("app").hidden = true;
  $("user-menu").hidden = true;
  document.body.classList.remove("customer-view");

  const form = $("login-form");
  form.elements.password.value = "";
  showFormError(form, message);
  form.hidden = false;
  $("code-form").hidden = true;
  $("login-view").hidden = false;
  form.elements.email.focus();
}

/** The password was right and a code was emailed: ask for it in place of the password form. */
function showCodeStep(sentTo) {
  const form = $("code-form");
  form.reset();
  showFormError(form, null);
  $("code-sent-to").textContent = `We emailed a 6-digit code to ${sentTo}. It works for 10 minutes.`;
  $("login-form").hidden = true;
  form.hidden = false;
  form.elements.code.focus();
}

async function showApp(user) {
  resetState();
  state.user = user;
  $("login-view").hidden = true;
  $("app").hidden = false;
  $("user-menu").hidden = false;
  $("user-email").textContent = isStaff() ? `${user.email} · ${staffRoleName(user.staffRole)}` : user.email;
  document.body.classList.toggle("not-manager", isStaff() && user.staffRole !== "MANAGER");
  $("new-customer").hidden = !isStaff();
  $("audit-log").hidden = !isStaff();
  $("sidebar").hidden = !isStaff();
  $("notifications").hidden = isStaff();
  $("my-data").hidden = isStaff();
  document.body.classList.toggle("customer-view", !isStaff());
  if (!isStaff()) watchNotifications();

  if (isStaff()) {
    await refreshHelpUnread();
    renderDetail();
    await loadCustomers();
  } else {
    await selectCustomer(user.customerId);
    openPayLinkDialog();
  }
}

async function start() {
  let user;
  try {
    user = await api("/api/auth/me", { expectSignedOut: true });
  } catch (error) {
    showLogin(error.status === 401 ? null : error.message);
    return;
  }
  await showApp(user);
}

$("login-form").onsubmit = async (event) => {
  event.preventDefault();
  const form = event.target;
  const submit = form.querySelector('[type="submit"]');
  submit.disabled = true;
  showFormError(form, null);
  try {
    const answer = await api("/api/auth/login", {
      method: "POST",
      expectSignedOut: true,
      form: { email: form.elements.email.value.trim(), password: form.elements.password.value },
    });
    form.elements.password.value = "";
    if (answer?.codeRequired) {
      showCodeStep(answer.sentTo);
      return;
    }
    form.reset();
    await start();
  } catch (error) {
    showFormError(form, error.message);
    form.elements.password.value = "";
  } finally {
    submit.disabled = false;
  }
};

$("code-form").onsubmit = async (event) => {
  event.preventDefault();
  const form = event.target;
  const code = form.elements.code.value.trim();
  if (!/^\d{6}$/.test(code)) {
    showFormError(form, "Enter the 6 digits from the email.");
    return;
  }
  const submit = form.querySelector('[type="submit"]');
  submit.disabled = true;
  showFormError(form, null);
  try {
    await api("/api/auth/login/code", { method: "POST", expectSignedOut: true, body: { code } });
    $("login-form").reset();
    await start();
  } catch (error) {
    if (/sign in again/i.test(error.message)) {
      showLogin(error.message);
    } else {
      showFormError(form, error.message);
      form.elements.code.value = "";
      form.elements.code.focus();
    }
  } finally {
    submit.disabled = false;
  }
};

$("code-back").onclick = () => showLogin();

/* Two-step sign-in settings: off → send code → enter code → on; on → enter password → off. */

let twoStep = null;

async function openTwoStepDialog() {
  const form = $("two-step-form");
  form.reset();
  showFormError(form, null);
  clearFieldErrors(form);
  try {
    twoStep = { ...(await api("/api/auth/two-step")), codeSent: false };
  } catch (error) {
    toast(error.message, "error");
    return;
  }
  renderTwoStepDialog();
  $("two-step-dialog").showModal();
}

function renderTwoStepDialog() {
  const { enabled, available, email, codeSent } = twoStep;
  const action = $("two-step-action");
  $("two-step-code-field").hidden = enabled || !codeSent;
  $("two-step-password-field").hidden = !enabled;
  action.hidden = !enabled && !available;
  if (enabled) {
    $("two-step-status").textContent = `On. After your password, you also enter a code we email to ${email}.`;
    action.textContent = "Turn off";
  } else if (!available) {
    $("two-step-status").textContent = "Off. It can't be turned on because this bank has no email set up to send codes.";
  } else if (codeSent) {
    $("two-step-status").textContent = `We emailed a 6-digit code to ${email}. Enter it to turn on two-step sign-in.`;
    action.textContent = "Turn on";
  } else {
    $("two-step-status").textContent = `Off. When it's on, signing in also needs a 6-digit code we email to ${email}, so a stolen password alone isn't enough. We'll send a code now to check it arrives.`;
    action.textContent = "Send code";
  }
}

$("two-step").onclick = openTwoStepDialog;

$("two-step-form").onsubmit = async (event) => {
  event.preventDefault();
  const form = event.target;
  const action = $("two-step-action");
  action.disabled = true;
  showFormError(form, null);
  clearFieldErrors(form);
  try {
    if (twoStep.enabled) {
      twoStep = { ...(await api("/api/auth/two-step/turn-off", { method: "POST", body: { password: form.elements.password.value } })), codeSent: false };
      form.reset();
      toast("Two-step sign-in turned off.");
    } else if (!twoStep.codeSent) {
      await api("/api/auth/two-step/start", { method: "POST" });
      twoStep.codeSent = true;
    } else {
      twoStep = { ...(await api("/api/auth/two-step/confirm", { method: "POST", body: { code: form.elements.code.value.trim() } })), codeSent: false };
      form.reset();
      toast("Two-step sign-in is on.");
    }
    renderTwoStepDialog();
    if (twoStep.codeSent) form.elements.code.focus();
  } catch (error) {
    // A code that expired or was tried too often can't be used again: start over with a new one.
    if (error.status === 410) twoStep.codeSent = false;
    renderTwoStepDialog();
    showFormError(form, error.message);
  } finally {
    action.disabled = false;
  }
};

/* Notifications: the same things as transaction emails, for customers, with a count of new ones. */

const NOTIFICATION_CHECK_MS = 60_000;
// Each check counts as using the session, so checks stop once nobody has touched the page for a while.
// Otherwise a page left open would never be signed out after 30 minutes unused.
const NOTIFICATION_IDLE_MS = 25 * 60_000;
let notificationTimer = null;
let lastActivity = Date.now();
for (const kind of ["pointerdown", "keydown", "scroll", "touchstart"]) {
  document.addEventListener(kind, () => { lastActivity = Date.now(); }, { passive: true, capture: true });
}

/** Conversations with something new: on the Help button for customers, on the Help requests tile for staff. */
function showHelpUnread(count) {
  state.helpUnread = count;
  const badge = $("help-count");
  badge.textContent = count > 99 ? "99+" : String(count);
  badge.hidden = isStaff() || count === 0;
  $("help").setAttribute("aria-label", isStaff() || count === 0 ? "Help" : `Help, ${count} new ${count === 1 ? "message" : "messages"}`);
}

async function refreshHelpUnread() {
  try {
    showHelpUnread((await api("/api/help-requests/unread")).count);
  } catch {
    // Not worth an error: the count shows again next time.
  }
}

function showUnreadCount(unread) {
  const count = $("notifications-count");
  count.textContent = unread > 99 ? "99+" : String(unread);
  count.hidden = unread === 0;
  $("notifications").setAttribute("aria-label", unread === 0 ? "Notifications" : `Notifications, ${unread} new`);
}

/** Checks for new ones now and then every minute, while the page is open, in view and in use. */
function watchNotifications() {
  clearInterval(notificationTimer);
  const check = async () => {
    if (document.visibilityState !== "visible" || $("user-menu").hidden || isStaff()) return;
    if (Date.now() - lastActivity > NOTIFICATION_IDLE_MS) return;
    try {
      showUnreadCount((await api("/api/notifications")).unread);
      await refreshHelpUnread();
    } catch {
      // Shown again at the next check; a signed-out session is handled by api().
    }
  };
  check();
  notificationTimer = setInterval(check, NOTIFICATION_CHECK_MS);
}

async function openNotifications() {
  let inbox;
  try {
    inbox = await api("/api/notifications");
  } catch (error) {
    toast(error.message, "error");
    return;
  }
  const { latest } = inbox;
  $("notifications-empty").hidden = latest.length > 0;
  // The ones that were new stay highlighted while the list is open, though they now count as read.
  $("notifications-list").replaceChildren(...latest.map((item) => el("li", { class: item.read ? "" : "unread" },
    el("strong", {}, item.title),
    item.detail ? el("small", {}, item.detail) : null,
    el("small", {}, dateFormat.format(new Date(item.createdAt))))));
  $("notifications-dialog").showModal();
  if (inbox.unread > 0) {
    try {
      await api("/api/notifications/read", { method: "POST", body: { upToId: latest[0].id } });
      showUnreadCount(0);
    } catch {
      // Still shown as new next time; nothing else depends on it.
    }
  }
}

$("notifications").onclick = openNotifications;

/**
 * The name in the top corner goes back to the start, as on most bank sites: for a customer the page
 * with all their accounts, loans and cards; for staff the welcome screen. Signed out, the link just
 * loads the page again. Ctrl-click and the like still open it in a new tab.
 */
$("home").onclick = async (event) => {
  if (!state.user || event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
  event.preventDefault();
  window.scrollTo({ top: 0 });
  if (isStaff()) {
    state.findAccount = false;
    state.audit = null;
    state.help = null;
    state.loanBoard = null;
    state.dashboard = null;
    state.report = null;
    state.flagBoard = null;
    state.disputeBoard = null;
    state.dashboard = null;
    state.report = null;
    closeCustomer();
  } else {
    // Fetched again, so balances are up to date.
    await selectCustomer(state.user.customerId);
  }
};

/* Signed-in devices: where this person is signed in, and signing the others out. */

async function openDevicesDialog() {
  showFormError($("devices-dialog").querySelector("form"), null);
  $("sign-ins").open = false;
  await renderSignIns();
  if (await renderDevices()) $("devices-dialog").showModal();
}

const SIGN_IN_OUTCOMES = {
  SIGNED_IN: ["badge-money", "Signed in"],
  WRONG_PASSWORD: ["badge-danger", "Wrong password"],
  WRONG_CODE: ["badge-danger", "Wrong code"],
};

/** This person's own sign-ins and failed tries, newest first. The device list still works without them. */
async function renderSignIns() {
  const entries = await api("/api/auth/sign-ins").catch(() => null);
  $("sign-ins").hidden = entries === null;
  $("sign-ins-list").replaceChildren(...(entries?.length ? entries.map((entry) => {
    const [style, label] = SIGN_IN_OUTCOMES[entry.outcome] ?? ["badge-off", entry.outcome];
    return el("li", {},
      el("div", {},
        el("strong", {}, entry.browser),
        el("p", { class: "muted" }, `${entry.network} · ${dateFormat.format(new Date(entry.at))}`)),
      el("span", { class: `badge ${style}` }, label));
  }) : [el("li", { class: "muted" }, "Nothing yet. Sign-ins from now on show here.")]));
}

/** Loads and shows the list. False if it could not be loaded. */
async function renderDevices() {
  let devices;
  try {
    devices = await api("/api/auth/devices");
  } catch (error) {
    toast(error.message, "error");
    return false;
  }
  $("devices-list").replaceChildren(...devices.map((device) => el("li", {},
    el("div", {},
      el("strong", {}, device.browser),
      el("small", {}, `${device.network} · ${device.address}`),
      el("small", {}, device.current
        ? `This device · signed in ${dateFormat.format(new Date(device.signedInAt))}`
        : `Last active ${dateFormat.format(new Date(device.lastSeenAt))} · signed in ${dateFormat.format(new Date(device.signedInAt))}`)),
    device.current
      ? el("span", { class: "badge badge-security" }, "This device")
      : el("button", { type: "button", class: "danger", onclick: (event) => signOutDevice(device, event.target) }, "Sign out"))));
  $("devices-sign-out-others").hidden = !devices.some((device) => !device.current);
  return true;
}

async function signOutDevice(device, button) {
  button.disabled = true;
  try {
    await api(`/api/auth/devices/${encodeURIComponent(device.id)}`, { method: "DELETE" });
    toast(`${device.browser} is signed out.`);
  } catch (error) {
    // Already gone counts as done: the list below will no longer show it.
    if (error.status !== 404) showFormError($("devices-dialog").querySelector("form"), error.message);
  }
  await renderDevices();
}

$("devices").onclick = openDevicesDialog;
$("my-data").onclick = confirmDownloadMyData;

$("devices-sign-out-others").onclick = async (event) => {
  const button = event.target;
  button.disabled = true;
  try {
    const { signedOut } = await api("/api/auth/devices/sign-out-others", { method: "POST" });
    toast(signedOut === 1 ? "1 other device is signed out." : `${signedOut} other devices are signed out.`);
    await renderDevices();
  } catch (error) {
    showFormError($("devices-dialog").querySelector("form"), error.message);
  } finally {
    button.disabled = false;
  }
};

$("audit-log").onclick = () => openAuditLog();
$("help").onclick = () => openHelp();

$("sign-out").onclick = async () => {
  try {
    await api("/api/auth/logout", { method: "POST" });
    // A full reload leaves nothing from this session in memory.
    window.location.reload();
  } catch (error) {
    toast(error.message, "error");
  }
};

/* ---------- Setup ---------- */

$("new-customer").onclick = () => openCustomerDialog();
$("change-password").onclick = openPasswordDialog;

$("set-login-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  submitDialog($("set-login-dialog"), form, async () => {
    await api(`/api/customers/${state.customer.id}/login`, {
      method: "PUT",
      body: { password: form.elements.password.value },
    });
    form.reset();
    toast("Password saved.");
  });
};

$("password-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  submitDialog($("password-dialog"), form, async () => {
    await api("/api/auth/password", {
      method: "POST",
      body: {
        currentPassword: form.elements.currentPassword.value,
        newPassword: form.elements.newPassword.value,
      },
    });
    form.reset();
    toast("Password changed.");
  });
};

document.querySelectorAll("dialog [data-cancel]").forEach((button) => {
  button.onclick = () => button.closest("dialog").close();
});

$("customer-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  const body = {
    firstName: form.elements.firstName.value.trim(),
    lastName: form.elements.lastName.value.trim(),
    email: form.elements.email.value.trim(),
  };
  submitDialog($("customer-dialog"), form, async () => {
    const saved = editingCustomerId === null
      ? await api("/api/customers", { method: "POST", body })
      : await api(`/api/customers/${editingCustomerId}`, { method: "PUT", body });
    await loadCustomers();
    if (editingCustomerId === null) {
      await selectCustomer(saved.id);
    } else {
      state.customer = saved;
      state.detailError = null;
      renderCustomers();
      renderDetail();
    }
    toast("Customer saved.");
  });
};

$("account-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  submitDialog($("account-dialog"), form, async () => {
    const created = await api("/api/accounts", {
      method: "POST",
      body: { customerId: state.customer.id, type: form.elements.type.value, currency: form.elements.currency.value },
    });
    await selectCustomer(state.customer.id);
    await selectAccount(created.id);
    toast("Account opened.");
  });
};

$("loan-form").oninput = updateLoanQuote;

$("loan-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  submitDialog($("loan-dialog"), form, async () => {
    const months = form.elements.months.value.trim();
    const created = await api("/api/loans", {
      method: "POST",
      // The amount goes as a string, like other amounts, so no cents are lost.
      body: {
        accountId: Number(form.elements.accountId.value),
        amount: form.elements.amount.value.trim(),
        months: /^\d+$/.test(months) ? Number(months) : null,
        purpose: form.elements.purpose.value.trim(),
      },
    });
    await refreshAfterLoanChange(created);
    toast("Loan request sent. We'll answer here.");
  });
};

$("card-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  submitDialog($("card-dialog"), form, async () => {
    const card = await api("/api/cards", {
      method: "POST",
      body: { customerId: state.customer.id, creditLimit: form.elements.creditLimit.value.trim() },
    });
    if (approvalAsked(card)) return;
    toast("Card issued.");
    await refreshAfterCardChange(card);
  });
};

$("scheduled-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  submitDialog($("scheduled-dialog"), form, async () => {
    const day = form.elements.dayOfMonth.value.trim();
    await api("/api/scheduled-payments", {
      method: "POST",
      // The amount is sent as a string, so no cents are lost on the way.
      body: {
        fromAccountId: Number(form.elements.fromAccountId.value),
        toAccountNumber: form.elements.toAccountNumber.value.trim(),
        amount: form.elements.amount.value.trim(),
        dayOfMonth: /^\d{1,2}$/.test(day) ? Number(day) : null,
        reference: form.elements.reference.value.trim() || null,
      },
    });
    toast("Monthly payment set up.");
    await refreshScheduled();
  });
};

$("split-add").onclick = () => {
  addSplitPerson();
  updateSplitPreview();
  $("split-people").lastElementChild?.querySelector("input")?.focus();
};
$("split-form").elements.total.addEventListener("input", updateSplitPreview);
$("split-form").elements.includeMe.addEventListener("change", updateSplitPreview);

$("split-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  submitDialog($("split-dialog"), form, async () => {
    const result = await api("/api/money-requests/split", {
      method: "POST",
      // The total is sent as a string, so no cents are lost on the way.
      body: {
        toAccountId: Number(form.elements.toAccountId.value),
        total: form.elements.total.value.trim().replace(/,/g, ""),
        includeMe: form.elements.includeMe.checked,
        accountNumbers: splitNumbers(),
        note: form.elements.note.value.trim() || null,
      },
    });
    const count = result.requests.length;
    toast(`Bill split: ${count} ${count === 1 ? "request" : "requests"} sent.`);
    await refreshMoneyRequests();
  });
};

$("request-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  submitDialog($("request-dialog"), form, async () => {
    await api("/api/money-requests", {
      method: "POST",
      // The amount is sent as a string, so no cents are lost on the way.
      body: {
        toAccountId: Number(form.elements.toAccountId.value),
        fromAccountNumber: form.elements.fromAccountNumber.value.trim().replace(/[\s-]/g, ""),
        amount: form.elements.amount.value.trim(),
        note: form.elements.note.value.trim() || null,
      },
    });
    toast("Request sent. They will see it in the app.");
    await refreshMoneyRequests();
  });
};

$("pay-request-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  submitDialog($("pay-request-dialog"), form, async () => {
    await api(`/api/money-requests/${payingRequest.id}/pay`, {
      method: "POST",
      body: { fromAccountId: Number(form.elements.fromAccountId.value) },
    });
    toast(`Paid ${moneyFormat.format(payingRequest.amount)}.`);
    await refreshMoneyRequests({ withAccounts: true });
  });
};

$("replace-card-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  submitDialog($("replace-card-dialog"), form, async () => {
    const updated = await api(`/api/cards/${replacingCard.id}/replace`, {
      method: "POST",
      body: { reason: form.elements.reason.value },
    });
    toast(`Card ending ${replacingCard.lastFour} cancelled. Your new card ends in ${updated.lastFour}.`);
    await refreshAfterCardChange(updated);
  });
};

$("payee-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  submitDialog($("payee-dialog"), form, async () => {
    await api("/api/payees", {
      method: "POST",
      body: {
        customerId: state.customer.id,
        name: form.elements.name.value.trim(),
        accountNumber: form.elements.accountNumber.value.trim(),
      },
    });
    toast("Payee saved.");
    await refreshPayees();
  });
};

$("sweep-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  const account = sweepAccount;
  submitDialog($("sweep-dialog"), form, async () => {
    await api(`/api/accounts/${account.id}/sweep`, {
      method: "PUT",
      // As a string, so no cents are lost on the way.
      body: { savingsAccountId: Number(form.elements.savingsAccountId.value), keepAmount: form.elements.keepAmount.value.trim().replace(/,/g, "") },
    });
    toast("Auto-sweep saved. It first runs tomorrow.");
    await selectAccount(account.id);
  });
};

$("round-up-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  const account = roundUpAccount;
  submitDialog($("round-up-dialog"), form, async () => {
    await api(`/api/accounts/${account.id}/round-up`, {
      method: "PUT",
      body: { savingsAccountId: Number(form.elements.savingsAccountId.value), roundTo: Number(form.elements.roundTo.value) },
    });
    toast("Round-ups saved.");
    await selectAccount(account.id);
  });
};

$("holder-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  const account = holderAccount;
  submitDialog($("holder-dialog"), form, async () => {
    const email = form.elements.email.value.trim();
    const found = await api(`/api/customers?email=${encodeURIComponent(email)}`);
    const customer = found.content[0];
    if (!customer) throw new ApiError("No customer has that email.", 404, { email: "No customer has that email." });
    await api(`/api/accounts/${account.id}/holders`, { method: "POST", body: { customerId: customer.id } });
    toast(`${customer.firstName} ${customer.lastName} now holds this account too.`);
    await selectAccount(account.id);
  });
};

$("qr-form").elements.amount.addEventListener("input", updateQr);
$("qr-form").onsubmit = (event) => event.preventDefault();

$("qr-copy").onclick = async () => {
  try {
    await navigator.clipboard.writeText($("qr-link").value);
    toast("Link copied. Send it to the person paying you.");
  } catch {
    $("qr-link").select(); // Copying isn't allowed here; selected, so it can be copied by hand.
  }
};

$("pay-link-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  const to = payingLink.accountNumber;
  submitDialog($("pay-link-dialog"), form, async () => {
    const from = Number(form.elements.fromAccountId.value);
    // As a string, so no cents are lost on the way.
    await sendTransfer(from, { toAccountNumber: to, amount: form.elements.amount.value.trim().replace(/,/g, "") });
    toast(`Paid ${moneyFormat.format(form.elements.amount.value.trim().replace(/,/g, ""))} to ${to}.`);
    await selectCustomer(state.customer.id);
    await selectAccount(from);
  });
};

$("pot-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  const account = potAccount;
  submitDialog($("pot-dialog"), form, async () => {
    const target = form.elements.targetAmount.value.trim().replace(/,/g, "");
    await api(`/api/accounts/${account.id}/pots`, {
      method: "POST",
      body: { name: form.elements.name.value.trim(), targetAmount: target || null },
    });
    toast("Pot made. Add money to it whenever you like.");
    await selectAccount(account.id);
  });
};

$("deposit-form").oninput = updateDepositPreview;

$("deposit-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  const account = depositAccount;
  submitDialog($("deposit-dialog"), form, async () => {
    await api(`/api/accounts/${account.id}/fixed-deposits`, {
      method: "POST",
      // As a string, so no cents are lost on the way.
      body: { amount: form.elements.amount.value.trim().replace(/,/g, ""), months: Number(form.elements.months.value) },
    });
    toast("Fixed deposit opened.");
    await selectAccount(account.id);
  });
};

$("recurring-deposit-form").oninput = updateRecurringDepositPreview;

$("recurring-deposit-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  const account = recurringDepositAccount;
  submitDialog($("recurring-deposit-dialog"), form, async () => {
    await api(`/api/accounts/${account.id}/recurring-deposits`, {
      method: "POST",
      // As a string, so no cents are lost on the way.
      body: { monthlyAmount: form.elements.monthlyAmount.value.trim().replace(/,/g, ""), months: Number(form.elements.months.value) },
    });
    toast("Recurring deposit opened. The first payment has been taken.");
    await selectAccount(account.id);
  });
};

$("pot-money-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  const { account, pot, way } = potMove;
  submitDialog($("pot-money-dialog"), form, async () => {
    await api(`/api/accounts/${account.id}/pots/${pot.id}/${way}`, {
      method: "POST",
      // As a string, so no cents are lost on the way.
      body: { amount: form.elements.amount.value.trim().replace(/,/g, "") },
    });
    toast(way === "add" ? `Added to ${pot.name}.` : `Taken out of ${pot.name}.`);
    await selectAccount(account.id);
  });
};

$("nickname-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  const account = nicknameAccount;
  submitDialog($("nickname-dialog"), form, () => saveNickname(account, form.elements.nickname.value.trim()));
};

$("nickname-remove").onclick = () => {
  const form = $("nickname-form");
  const account = nicknameAccount;
  submitDialog($("nickname-dialog"), form, () => saveNickname(account, ""));
};

$("category-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  const { account, entry } = categoryEntry;
  submitDialog($("category-dialog"), form, async () => {
    await api(`/api/accounts/${account.id}/transactions/${entry.id}/category`, {
      method: "PUT", body: { category: form.elements.category.value },
    });
    toast("Category saved.");
    await refreshCategories(account);
  });
};

$("category-reset").onclick = () => {
  const form = $("category-form");
  const { account, entry } = categoryEntry;
  submitDialog($("category-dialog"), form, async () => {
    await api(`/api/accounts/${account.id}/transactions/${entry.id}/category`, { method: "DELETE" });
    toast("Category reset.");
    await refreshCategories(account);
  });
};

$("budget-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  const account = budgetAccount;
  submitDialog($("budget-dialog"), form, async () => {
    await api(`/api/accounts/${account.id}/budgets/${form.elements.category.value}`, {
      method: "PUT",
      body: { amount: form.elements.amount.value.trim().replace(/,/g, "") },
    });
    toast("Budget saved.");
    await selectAccount(account.id);
  });
};

$("dispute-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  const { kind, entry } = reportingPayment;
  submitDialog($("dispute-dialog"), form, async () => {
    if (!form.elements.reason.value) {
      throw new ApiError("Pick what went wrong.", 400, { reason: "Pick what went wrong." });
    }
    await api("/api/disputes", {
      method: "POST",
      body: {
        kind,
        transactionId: entry.id,
        reason: form.elements.reason.value || null,
        details: form.elements.details.value.trim() || null,
      },
    });
    toast("Thank you. We'll look into it and tell you what we decide.");
    state.disputes = await fetchDisputes(state.customer.id);
    renderDetail();
  });
};

$("dispute-decision-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  const { dispute, outcome } = decidingDispute;
  submitDialog($("dispute-decision-dialog"), form, async () => {
    await api(`/api/disputes/${dispute.id}/resolve`, {
      method: "POST",
      body: { outcome, answer: form.elements.answer.value.trim() || null },
    });
    toast(outcome === "REFUNDED" ? "Refunded. The customer has been told." : "Not refunded. The customer has been told.");
    await openDisputeBoard();
  });
};

$("flag-review-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  const { flag, outcome } = reviewingFlag;
  submitDialog($("flag-review-dialog"), form, async () => {
    await api(`/api/payment-flags/${flag.id}/review`, {
      method: "POST",
      body: { outcome, note: form.elements.note.value.trim() || null },
    });
    toast(outcome === "FRAUD" ? "Recorded as fraud." : "Recorded as fine.");
    await openFlagBoard();
  });
};

$("goal-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  const account = goalAccount;
  submitDialog($("goal-dialog"), form, async () => {
    await api(`/api/accounts/${account.id}/goal`, {
      method: "PUT",
      body: {
        name: form.elements.name.value.trim(),
        targetAmount: form.elements.targetAmount.value.trim().replace(/,/g, ""),
        targetDate: form.elements.targetDate.value || null,
      },
    });
    toast("Goal saved.");
    await selectAccount(account.id);
  });
};

$("spending-alert-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  const account = spendingAlertAccount;
  submitDialog($("spending-alert-dialog"), form, async () => {
    await api(`/api/accounts/${account.id}/spending-alert`, {
      method: "PUT",
      body: { amount: form.elements.amount.value.trim().replace(/,/g, "") },
    });
    toast("Spending alert saved.");
    await selectAccount(account.id);
  });
};

$("confirm-form").onsubmit = (event) => {
  event.preventDefault();
  submitDialog($("confirm-dialog"), event.target, () => confirmAction());
};

$("forgot-password").onclick = () => {
  const form = $("forgot-form");
  form.reset();
  form.elements.email.value = $("login-form").elements.email.value.trim();
  showFormError(form, null);
  clearFieldErrors(form);
  $("forgot-dialog").showModal();
};

$("forgot-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  submitDialog($("forgot-dialog"), form, async () => {
    await api("/api/auth/password-reset", {
      method: "POST",
      expectSignedOut: true,
      body: { email: form.elements.email.value.trim() },
    });
    toast("If that email has an account, a reset link is on its way. It works for 30 minutes.");
  });
};

// The link's token is in the fragment. It is removed from the address bar straight away, so it
// doesn't stay in the browser's history.
const resetLink = window.location.hash.match(/^#reset=([\w-]+)$/);
if (resetLink) history.replaceState(null, "", window.location.pathname);

$("reset-form").onsubmit = (event) => {
  event.preventDefault();
  const form = event.target;
  submitDialog($("reset-dialog"), form, async () => {
    await api("/api/auth/password-reset/confirm", {
      method: "POST",
      expectSignedOut: true,
      body: { token: resetLink[1], newPassword: form.elements.newPassword.value },
    });
    form.reset();
    toast("Password changed. You can sign in with it now.");
  });
};

/** After start(), because showing the sign-in page closes any open dialog. */
function openResetDialogFromLink() {
  if (resetLink) $("reset-dialog").showModal();
}

start().then(openResetDialogFromLink).catch((error) => {
  state.detailError = error.message;
  renderDetail();
});

/** A ZIP of everything the bank holds about the customer. They are emailed that a copy was made. */
function confirmDownloadMyData() {
  openConfirm("Download my data",
    "You'll get a ZIP file with everything we hold about you: your details, accounts, transactions, cards, loans and messages. Keep it somewhere safe: anyone with the file can read it. We'll email you that a copy was made.",
    async () => {
      await download("/api/my-data", "my-bank-data.zip", "application/zip");
      toast("Your data was downloaded.");
    }, "Download");
}

/* ---------- Children's accounts ---------- */

const WEEKDAYS = ["MONDAY", "TUESDAY", "WEDNESDAY", "THURSDAY", "FRIDAY", "SATURDAY", "SUNDAY"];
const weekdayName = (day) => day.charAt(0) + day.slice(1).toLowerCase();

/** The customer's parent, if they are a child, and their children. Undefined when it can't be loaded. */
async function fetchFamily(customerId) {
  try {
    return await api(isStaff() ? `/api/children?customerId=${customerId}` : "/api/children");
  } catch {
    return undefined;
  }
}

async function refreshFamily(message) {
  state.family = await fetchFamily(state.customer.id);
  if (message) toast(message);
  renderDetail();
}

/** Staff link a child to a parent; a child sees who their parent is; a parent manages their children. */
function familySection(customer) {
  const family = state.family;
  if (family === undefined) return isStaff() ? el("p", { class: "muted" }, "Family could not be loaded.") : null;
  if (isStaff()) return staffFamilySection(customer, family);
  if (family.parentCustomerId != null) {
    return el("p", { class: "notify-row muted" },
      `${family.parentName ?? "Your parent or guardian"} can see your accounts, pay you pocket money and set the most you can send in a day. They can't move your money.`);
  }
  if (!family.children.length) return null;
  return el("div", { class: "spaced-top" },
    el("h3", {}, "Your children"),
    ...family.children.map((child) => childCard(child)));
}

function staffFamilySection(customer, family) {
  const parentRow = family.parentCustomerId != null
    ? el("p", { class: "notify-row" },
      el("span", {}, "Child of ", el("strong", {}, family.parentName ?? `customer ${family.parentCustomerId}`), ". "),
      el("button", { type: "button", onclick: () => selectCustomer(family.parentCustomerId) }, "Open parent"),
      el("button", {
        type: "button",
        class: "danger",
        onclick: () => openConfirm("Unlink from parent",
          `${customer.firstName}'s parent will no longer see their accounts, pocket money stops and the parent's limit is removed. ${customer.firstName} is emailed.`,
          async () => {
            await api(`/api/children/${customer.id}`, { method: "DELETE" });
            await refreshFamily("Unlinked.");
          }, "Unlink"),
      }, "Unlink"))
    : null;
  const childRows = family.children.map((child) => el("li", { class: "notify-row" },
    el("span", {}, child.name ?? `Customer ${child.customerId}`),
    el("button", { type: "button", onclick: () => selectCustomer(child.customerId) }, "Open")));

  let form = null;
  if (family.parentCustomerId == null && !family.children.length) {
    const parentId = el("input", { name: "parentCustomerId", inputmode: "numeric", autocomplete: "off", "aria-label": "Parent's customer number" });
    const error = el("span", { class: "field-error", role: "alert" });
    const link = el("button", { type: "submit" }, "Link");
    form = el("form", {
      class: "money-form",
      novalidate: "",
      onsubmit: async (event) => {
        event.preventDefault();
        error.textContent = "";
        const value = parentId.value.trim();
        if (!/^\d{1,18}$/.test(value)) {
          error.textContent = "Enter the parent's customer number.";
          return;
        }
        link.disabled = true;
        try {
          await api("/api/children", { method: "POST", body: { childCustomerId: customer.id, parentCustomerId: Number(value) } });
          await refreshFamily(`${customer.firstName} is now linked to their parent, and has been emailed.`);
        } catch (failure) {
          error.textContent = failure.fieldErrors?.parentCustomerId ?? failure.message;
          link.disabled = false;
        }
      },
    }, el("label", {}, "Make a child of customer number", parentId), link, error);
  }
  if (!parentRow && !childRows.length && !form) return null;
  return el("details", { class: "goal", open: parentRow || childRows.length ? "" : null },
    el("summary", {}, "Family"),
    parentRow,
    childRows.length ? el("p", { class: "muted" }, "Children:") : null,
    childRows.length ? el("ul", { class: "plain-list" }, ...childRows) : null,
    form ? el("p", { class: "muted" }, "A child's parent or guardian sees their accounts, pays them pocket money and can set a lower daily transfer limit. Children can't have credit cards, loans or overdrafts.") : null,
    form);
}

/** One child, as their parent sees them. */
function childCard(child) {
  const name = child.name ?? "Your child";
  const history = state.childHistory?.childId === child.customerId ? state.childHistory : null;
  const accounts = child.accounts.map((account) => el("li", {},
    el("span", { class: "account-name" }, accountName(account), el("small", { class: "number muted" }, account.accountNumber)),
    el("span", { class: "money" }, inCurrency(account.balance, account)),
    el("button", { type: "button", onclick: () => showChildHistory(child, account) }, "History")));
  return el("div", { class: "goal" },
    el("div", { class: "goal-head" }, el("h3", {}, name)),
    child.accounts.length ? el("ul", { class: "plain-list" }, ...accounts) : el("p", { class: "muted" }, `${name} has no accounts yet.`),
    history ? childHistoryList(history) : null,
    pocketMoneyForm(child, name),
    childLimitForm(child, name));
}

async function showChildHistory(child, account) {
  try {
    const page = await api(`/api/children/${child.customerId}/accounts/${account.id}/transactions?size=20`);
    state.childHistory = { childId: child.customerId, account, entries: page.content };
  } catch (error) {
    toast(error.message, "error");
    return;
  }
  renderDetail();
}

function childHistoryList(history) {
  return el("div", {},
    el("p", { class: "muted" }, `Latest in ${accountName(history.account)}:`),
    history.entries.length
      ? el("ul", { class: "plain-list" }, ...history.entries.map((entry) => el("li", { class: "notify-row" },
        el("span", {}, entryLabel(entry), " ", el("small", { class: "muted" }, dateFormat.format(new Date(entry.createdAt)))),
        el("span", { class: "money" }, moneyFormat.format(entry.amount)))))
      : el("p", { class: "empty" }, "Nothing yet."));
}

function pocketMoneyForm(child, name) {
  const current = child.pocketMoney;
  const amount = el("input", { name: "amount", inputmode: "decimal", autocomplete: "off", placeholder: "0.00", value: current?.amount ?? "" });
  const day = el("select", { name: "day" }, ...WEEKDAYS.map((value) =>
    el("option", { value, selected: (current?.day ?? "SATURDAY") === value ? "" : null }, weekdayName(value))));
  const from = el("select", { name: "from" }, ...state.accounts.map((account) =>
    el("option", { value: account.id, selected: current?.fromAccountId === account.id ? "" : null }, `${accountName(account)} ${account.accountNumber}`)));
  const to = el("select", { name: "to" }, ...child.accounts.map((account) =>
    el("option", { value: account.id, selected: current?.toAccountId === account.id ? "" : null }, `${accountName(account)} ${account.accountNumber}`)));
  const error = el("span", { class: "field-error", role: "alert" });
  const save = el("button", { type: "submit" }, current ? "Change" : "Start pocket money");
  if (!state.accounts.length || !child.accounts.length) {
    return el("p", { class: "muted" }, "Pocket money needs an account of yours to pay from and one of theirs to pay into.");
  }
  const form = el("form", {
    class: "money-form",
    novalidate: "",
    onsubmit: async (event) => {
      event.preventDefault();
      error.textContent = "";
      const value = amount.value.trim().replace(/,/g, "");
      if (!AMOUNT_PATTERN.test(value) || Number(value) <= 0) {
        error.textContent = "Enter an amount, with at most 2 decimals.";
        return;
      }
      save.disabled = true;
      try {
        await api(`/api/children/${child.customerId}/pocket-money`, {
          method: "PUT",
          body: { amount: value, day: day.value, fromAccountId: Number(from.value), toAccountId: Number(to.value) },
        });
        await refreshFamily(`${name} gets ${moneyFormat.format(value)} every ${weekdayName(day.value)}.`);
      } catch (failure) {
        error.textContent = failure.fieldErrors?.amount ?? failure.message;
        save.disabled = false;
      }
    },
  }, el("label", {}, "Amount", amount), el("label", {}, "Every", day), el("label", {}, "From", from), el("label", {}, "Into", to), save);
  const stop = current ? el("button", {
    type: "button",
    onclick: () => openConfirm("Stop pocket money", `Stop paying ${name} pocket money?`, async () => {
      await api(`/api/children/${child.customerId}/pocket-money`, { method: "DELETE" });
      await refreshFamily("Pocket money stopped.");
    }, "Stop"),
  }, "Stop") : null;
  return el("details", { class: "spaced-top", open: current?.problem ? "" : null },
    el("summary", {}, current
      ? `Pocket money: ${moneyFormat.format(current.amount)} every ${weekdayName(current.day)}`
      : "Pocket money"),
    current ? el("p", { class: "muted" }, `Next on ${dayFormat.format(new Date(`${current.nextOn}T12:00:00`))}.`) : null,
    current?.problem ? el("p", { class: "form-error" }, `Last time it wasn't paid: ${current.problem}`) : null,
    form,
    stop ? el("div", { class: "button-row" }, stop) : null,
    error);
}

function childLimitForm(child, name) {
  const limits = child.transferLimit;
  const input = el("input", { name: "limit", inputmode: "decimal", autocomplete: "off", placeholder: "0.00", value: limits.parentLimit ?? "" });
  const error = el("span", { class: "field-error", role: "alert" });
  const save = el("button", { type: "submit" }, "Set limit");
  const form = el("form", {
    class: "money-form",
    novalidate: "",
    onsubmit: async (event) => {
      event.preventDefault();
      error.textContent = "";
      const value = input.value.trim().replace(/,/g, "");
      if (!AMOUNT_PATTERN.test(value)) {
        error.textContent = "Enter an amount, with at most 2 decimals.";
        return;
      }
      save.disabled = true;
      try {
        await api(`/api/children/${child.customerId}/limit`, { method: "PUT", body: { limit: value } });
        await refreshFamily(`${name} can now send up to ${moneyFormat.format(value)} a day. They have been emailed.`);
      } catch (failure) {
        error.textContent = failure.fieldErrors?.limit ?? failure.message;
        save.disabled = false;
      }
    },
  }, el("label", {}, "Most they can send in a day", input), save);
  const remove = limits.parentLimit != null ? el("button", {
    type: "button",
    onclick: async () => {
      try {
        await api(`/api/children/${child.customerId}/limit`, { method: "DELETE" });
        await refreshFamily("Your limit for them was removed.");
      } catch (failure) {
        error.textContent = failure.message;
      }
    },
  }, "Remove my limit") : null;
  return el("details", { class: "spaced-top" },
    el("summary", {}, `Daily transfer limit: ${moneyFormat.format(limits.dailyLimit)}`),
    el("p", { class: "muted" }, `The bank allows ${moneyFormat.format(limits.staffLimit ?? limits.bankLimit)}. You can set a lower one; ${name} can't remove it.`),
    form,
    remove ? el("div", { class: "button-row" }, remove) : null,
    error);
}

/* ---------- Currencies ---------- */

/** A transfer between accounts in different currencies: says what arrives, and at which rate, before sending. */
function confirmTransfer(account, toAccountNumber, quote, amount, who) {
  const rate = Number(quote.rate).toLocaleString(undefined, { maximumSignificantDigits: 6 });
  const to = who ? `${who.name} (${who.address})` : otherAccountText(toAccountNumber);
  const converts = quote.fromCurrency !== quote.toCurrency;
  openConfirm(converts ? "Send with currency conversion" : `Send to ${who.name}`,
    converts
      ? `${to} will get ${moneyFormat.format(quote.converted)} ${quote.toCurrency} for your ${moneyFormat.format(quote.amount)} ${quote.fromCurrency}. That is 1 ${quote.fromCurrency} = ${rate} ${quote.toCurrency}, including the bank's ${Number(quote.marginPercent)}% margin.`
      : `Send ${inCurrency(amount, account)} to ${to}? Check this is who you mean: money sent can't be taken back.`,
    async () => {
      if (!approvalAsked(await sendTransfer(account.id, { toAccountNumber, amount }))) toast("Transfer completed.");
      await selectAccount(account.id);
    }, "Send");
}

/** Staff set how many rupees one unit of each foreign currency is worth. */
async function openExchangeRates() {
  let rates;
  try {
    rates = await api("/api/exchange-rates");
  } catch (error) {
    toast(error.message, "error");
    return;
  }
  const dialog = el("dialog", { class: "rates-dialog" });
  const rows = rates.rates.map((rate) => {
    const input = el("input", { inputmode: "decimal", autocomplete: "off", value: rate.inrPerUnit ?? "", "aria-label": `Rupees per ${rate.currency}` });
    const error = el("span", { class: "field-error", role: "alert" });
    const save = el("button", { type: "submit", class: "manager-only" }, "Save");
    return el("form", {
      class: "money-form",
      novalidate: "",
      onsubmit: async (event) => {
        event.preventDefault();
        error.textContent = "";
        const value = input.value.trim().replace(/,/g, "");
        if (!/^\d{1,13}(\.\d{1,6})?$/.test(value) || Number(value) <= 0) {
          error.textContent = "Enter the rupees one unit is worth, with at most 6 decimals.";
          return;
        }
        save.disabled = true;
        try {
          await api(`/api/exchange-rates/${rate.currency}`, { method: "PUT", body: { inrPerUnit: value } });
          toast(`1 ${rate.currency} is now ${value} INR.`);
        } catch (failure) {
          error.textContent = failure.fieldErrors?.inrPerUnit ?? failure.message;
        }
        save.disabled = false;
      },
    }, el("label", {}, `1 ${rate.currency} =`, input), el("span", {}, "INR"), save,
      rate.updatedAt ? el("small", { class: "muted" }, `set ${dateFormat.format(new Date(rate.updatedAt))}`) : el("small", { class: "muted" }, "not set yet"),
      error);
  });
  dialog.append(
    el("h2", {}, "Exchange rates"),
    el("p", { class: "muted" }, `Rupees for one unit of each currency. Money converted between currencies gets this rate less the bank's ${Number(rates.marginPercent)}% margin, and customers see what arrives before sending. A new rate applies from now on.`),
    ...rows,
    el("div", { class: "actions" }, el("button", { type: "button", onclick: () => dialog.close() }, "Close")));
  dialog.addEventListener("close", () => dialog.remove());
  document.body.append(dialog);
  dialog.showModal();
}

/* ---------- Second approval ---------- */

/**
 * A big staff action is only asked for: the answer is the request (approvalRequired), not the result. Says so, and
 * true when that is what came back.
 */
function approvalAsked(result) {
  if (!result?.approvalRequired) return false;
  toast("Sent for approval. It happens once another manager approves it under Approvals.");
  return true;
}

/** Who each user id is (staff emails), for the lists below. Empty when it can't be loaded. */
async function staffNames(ids) {
  const unique = [...new Set(ids.filter((id) => id != null))];
  if (!unique.length) return {};
  return api(`/api/auth/audit/actors?ids=${unique.join(",")}`).catch(() => ({}));
}

function staffDialog() {
  const dialog = el("dialog", { class: "rates-dialog" });
  dialog.addEventListener("close", () => dialog.remove());
  document.body.append(dialog);
  return dialog;
}

/** A staff email from staffNames, or the bare id when it is not known. */
function actorName(names, id) {
  return names[id] ?? `user ${id}`;
}

/** Requests waiting for a second member of staff; you can't approve your own, only take it back. */
async function openApprovals(dialog = staffDialog()) {
  let waiting;
  let names;
  try {
    waiting = await api("/api/approvals");
    names = await staffNames(waiting.map((approval) => approval.requestedByUserId));
  } catch (error) {
    toast(error.message, "error");
    dialog.remove();
    return;
  }
  const me = state.user?.userId;
  const decide = async (approval, action, message) => {
    try {
      await api(`/api/approvals/${approval.id}/${action}`, { method: "POST" });
      toast(message);
    } catch (error) {
      toast(error.message, "error");
    }
    dialog.replaceChildren();
    await openApprovals(dialog);
  };
  const rows = waiting.map((approval) => {
    const mine = approval.requestedByUserId === me;
    const lapsed = approval.status === "EXPIRED";
    return el("li", { class: "notify-row" },
      el("div", {},
        el("strong", {}, approval.summary),
        el("p", { class: "muted" }, `Asked by ${mine ? "you" : actorName(names, approval.requestedByUserId)}, ${dateFormat.format(new Date(approval.requestedAt))}`
          + (lapsed ? " · lapsed" : ` · lapses ${dateFormat.format(new Date(approval.expiresAt))}`))),
      el("span", { class: "button-row" },
        mine || lapsed ? null : el("button", { type: "button", class: "primary manager-only", onclick: () => decide(approval, "approve", "Approved and carried out.") }, "Approve"),
        el("button", { type: "button", class: mine ? "" : "danger manager-only", onclick: () => decide(approval, "reject", mine ? "Request taken back." : "Turned down.") }, mine ? "Take back" : "Turn down")));
  });
  dialog.append(
    el("h2", {}, "Approvals"),
    el("p", { class: "muted" }, "Big deposits, withdrawals and transfers, overdraft increases, raised transfer limits and large card limits happen only when a manager other than whoever asked approves them. If one can't be done right now (for example there isn't the money), nothing changes and it keeps waiting."),
    rows.length ? el("ul", { class: "plain-list" }, ...rows) : el("p", { class: "empty" }, "Nothing is waiting."),
    el("div", { class: "actions" }, el("button", { type: "button", onclick: () => dialog.close() }, "Close")));
  if (!dialog.open) dialog.showModal();
}

/** Staff and their colleagues. A new colleague waits for someone other than whoever added them. */
function staffRoleSelect(selected) {
  return el("select", { name: "role", "aria-label": "Role" }, ...Object.entries(STAFF_ROLES).map(([value, [name]]) =>
    el("option", value === selected ? { value, selected: "" } : { value }, name)));
}

function openStaffRoleDialog(member, done) {
  const role = staffRoleSelect(member.role);
  openFormDialog(`Role of ${member.email}`, "They are signed out everywhere and have the new role when they sign in again. All staff are emailed.",
    [el("label", {}, "Role", role)], "Change role", async () => {
      await api(`/api/auth/staff/${member.id}/role`, { method: "PUT", body: { role: role.value } });
      await done();
    });
}

async function openStaff(dialog = staffDialog()) {
  let staff;
  let names;
  try {
    staff = await api("/api/auth/staff");
    names = await staffNames(staff.map((member) => member.addedByUserId));
  } catch (error) {
    toast(error.message, "error");
    dialog.remove();
    return;
  }
  const me = state.user?.userId;
  const reload = async (message) => {
    if (message) toast(message);
    dialog.replaceChildren();
    await openStaff(dialog);
  };
  const rows = staff.map((member) => el("li", { class: "notify-row" },
    el("div", {},
      el("strong", {}, member.email, member.id === me ? " (you) " : " ", el("span", { class: "badge badge-off" }, staffRoleName(member.role))),
      el("p", { class: "muted" }, member.pending
        ? `Waiting for approval · added by ${member.addedByUserId === me ? "you" : actorName(names, member.addedByUserId)}`
        : `Since ${dayFormat.format(new Date(member.createdAt))}`)),
    member.pending ? el("span", { class: "button-row manager-only" },
      member.addedByUserId === me ? null : el("button", {
        type: "button",
        class: "primary",
        onclick: async () => {
          try {
            await api(`/api/auth/staff/${member.id}/approve`, { method: "POST" });
            await reload(`${member.email} can sign in now.`);
          } catch (error) {
            toast(error.message, "error");
          }
        },
      }, "Approve"),
      el("button", {
        type: "button",
        class: "danger",
        onclick: async () => {
          try {
            await api(`/api/auth/staff/${member.id}`, { method: "DELETE" });
            await reload("Turned down.");
          } catch (error) {
            toast(error.message, "error");
          }
        },
      }, member.addedByUserId === me ? "Take back" : "Turn down"))
      : member.id === me ? null : el("button", {
        type: "button",
        class: "manager-only",
        onclick: () => openStaffRoleDialog(member, () => reload(`${member.email} was signed out. The new role counts from their next sign-in.`)),
      }, "Change role")));

  const email = el("input", { type: "email", autocomplete: "off", "aria-label": "Email" });
  const password = el("input", { type: "password", autocomplete: "new-password", minlength: "12", "aria-label": "Password" });
  const error = el("span", { class: "field-error", role: "alert" });
  const add = el("button", { type: "submit" }, "Add");
  const role = staffRoleSelect("TELLER");
  const managers = staff.filter((member) => !member.pending && member.role === "MANAGER").length;
  const form = el("form", {
    class: "money-form",
    novalidate: "",
    onsubmit: async (event) => {
      event.preventDefault();
      error.textContent = "";
      if (!email.value.includes("@")) {
        error.textContent = "Enter their email.";
        return;
      }
      if (password.value.length < 12) {
        error.textContent = "Use at least 12 characters.";
        return;
      }
      add.disabled = true;
      try {
        const added = await api("/api/auth/staff", { method: "POST", body: { email: email.value.trim(), password: password.value, role: role.value } });
        await reload(added.pending ? `${added.email} was added and waits for another manager to approve them.` : `${added.email} can sign in now.`);
      } catch (failure) {
        error.textContent = Object.values(failure.fieldErrors ?? {}).join(" ") || failure.message;
        add.disabled = false;
      }
    },
  }, el("label", {}, "Email", email), el("label", {}, "Password", password), el("label", {}, "Role", role), add, error);

  dialog.append(
    el("h2", {}, "Staff"),
    rows.length ? el("ul", { class: "plain-list" }, ...rows) : null,
    el("ul", { class: "muted" }, ...Object.values(STAFF_ROLES).map(([name, what]) => el("li", {}, el("strong", {}, name), `: ${what}`))),
    el("div", { class: "manager-only" },
      el("h3", { class: "spaced-top" }, "Add a colleague"),
      el("p", { class: "muted" }, managers > 1
        ? "They can sign in once another manager, not you, approves them here. All staff are emailed. Share the password securely; they should change it."
        : "As the only manager, you can add people alone. Add a second manager, so that someone can approve your big actions. All staff are emailed. Share the password securely; they should change it."),
      form),
    el("div", { class: "actions" }, el("button", { type: "button", onclick: () => dialog.close() }, "Close")));
  if (!dialog.open) dialog.showModal();
}

/* ---------- Pay by name ---------- */

/** The customer's payment name: they pick and change it; staff see it and can remove a misleading one. */
function paymentAddressSection(customer) {
  const own = state.paymentAddress;
  if (own === undefined) return null;
  const reload = async (message) => {
    state.paymentAddress = await api(isStaff() ? `/api/payment-address?customerId=${customer.id}` : "/api/payment-address")
      .catch(() => undefined);
    toast(message);
    renderDetail();
  };
  const remove = own.address ? el("button", {
    type: "button",
    class: "danger",
    onclick: () => openConfirm("Remove payment name", `Remove ${own.address}? Anyone can then take it, and payments to it stop working.`, async () => {
      await api(isStaff() ? `/api/payment-address?customerId=${customer.id}` : "/api/payment-address", { method: "DELETE" });
      await reload("Payment name removed.");
    }, "Remove"),
  }, "Remove") : null;
  if (isStaff()) {
    if (!own.address) return null;
    return el("p", { class: "notify-row" },
      el("span", {}, "Payment name ", el("strong", {}, own.address), ` pays into ${own.accountNumber}.`), remove);
  }
  if (!state.accounts.length) return null;
  const handle = el("input", { autocomplete: "off", maxlength: "20", value: own.handle ?? "", placeholder: "ramu.k", "aria-label": "Payment name" });
  const account = el("select", {}, ...state.accounts.map((item) =>
    el("option", { value: item.id, selected: own.accountId === item.id ? "" : null }, `${accountName(item)} ${item.accountNumber}`)));
  const error = el("span", { class: "field-error", role: "alert" });
  const save = el("button", { type: "submit" }, own.address ? "Change" : "Pick this name");
  const form = el("form", {
    class: "money-form",
    novalidate: "",
    onsubmit: async (event) => {
      event.preventDefault();
      error.textContent = "";
      const value = handle.value.trim().toLowerCase().replace(/@bank$/, "");
      if (!/^[a-z][a-z0-9.]{2,19}$/.test(value) || value.includes("..") || value.endsWith(".")) {
        error.textContent = "Use 3 to 20 letters, digits and dots, starting with a letter.";
        return;
      }
      save.disabled = true;
      try {
        const saved = await api("/api/payment-address", { method: "PUT", body: { handle: value, accountId: Number(account.value) } });
        await reload(`People can now pay you at ${saved.address}.`);
      } catch (failure) {
        error.textContent = failure.fieldErrors?.handle ?? failure.message;
        save.disabled = false;
      }
    },
  }, el("label", {}, "Name", handle), el("span", {}, "@bank"), el("label", {}, "Pays into", account), save);
  return el("details", { class: "goal", open: own.address ? null : "" },
    el("summary", {}, own.address ? `Your payment name: ${own.address}` : "Pick a payment name"),
    el("p", { class: "muted" }, own.address
      ? `Anyone with an account here can pay you at ${own.address} instead of typing your account number. They see your first name and the first letter of your last name, nothing more.`
      : "A short name, like ramu@bank, that others can pay instead of typing your 12-digit account number. They see your first name and the first letter of your last name."),
    form,
    remove ? el("div", { class: "button-row" }, remove) : null,
    error);
}

/* ---------- Card spending controls ---------- */

/** Online, abroad and contactless use on or off, and a monthly cap. A purchase they stop is refused and explained. */
function cardControlsSection(card, controls) {
  if (!controls) return null;
  const toggle = (name, checked, label) => el("label", { class: "checkbox-row" },
    el("input", { type: "checkbox", name, checked: checked ? "" : null }), label);
  const cap = el("input", { name: "monthlyCap", inputmode: "decimal", autocomplete: "off", placeholder: "No cap", value: controls.monthlyCap ?? "" });
  const error = el("span", { class: "field-error", role: "alert" });
  const save = el("button", { type: "submit" }, "Save controls");
  const form = el("form", {
    novalidate: "",
    onsubmit: async (event) => {
      event.preventDefault();
      error.textContent = "";
      const capValue = cap.value.trim().replace(/,/g, "");
      if (capValue && (!AMOUNT_PATTERN.test(capValue) || Number(capValue) <= 0)) {
        error.textContent = "Enter a monthly cap above zero, or leave it empty for none.";
        return;
      }
      save.disabled = true;
      try {
        state.cardControls = await api(`/api/cards/${card.id}/controls`, {
          method: "PUT",
          body: {
            online: event.target.elements.online.checked,
            international: event.target.elements.international.checked,
            contactless: event.target.elements.contactless.checked,
            monthlyCap: capValue || null,
          },
        });
        toast("Card controls saved.");
        renderDetail();
      } catch (failure) {
        error.textContent = Object.values(failure.fieldErrors ?? {}).join(" ") || failure.message;
        save.disabled = false;
      }
    },
  },
  toggle("online", controls.online, "Online purchases"),
  toggle("international", controls.international, "Purchases abroad"),
  toggle("contactless", controls.contactless, "Contactless payments"),
  el("label", {}, "Most it can spend in a month", cap),
  el("div", { class: "actions" }, save),
  error);
  const off = [!controls.online && "online", !controls.international && "abroad", !controls.contactless && "contactless"].filter(Boolean);
  return el("details", { class: "goal spaced-top" },
    el("summary", {}, off.length || controls.monthlyCap != null
      ? `Spending controls: ${[off.length ? `${off.join(", ")} off` : null, controls.monthlyCap != null ? `cap ${moneyFormat.format(controls.monthlyCap)} a month` : null].filter(Boolean).join("; ")}`
      : "Spending controls"),
    el("p", { class: "muted" }, `Spent this month: ${moneyFormat.format(controls.monthSpent)}${controls.monthlyCap != null ? ` of ${moneyFormat.format(controls.monthlyCap)}` : ""}. A purchase these stop is refused, and you get an email saying why.`),
    form);
}

/* ---------- Interest certificate ---------- */

/** Interest earned in an Indian financial year (April to March), as a PDF for an income tax return. */
function interestCertificateRow(customer) {
  if (!state.accounts.length) return null;
  const today = new Date();
  const current = today.getMonth() >= 3 ? today.getFullYear() : today.getFullYear() - 1;
  const year = el("select", { "aria-label": "Financial year" }, ...Array.from({ length: 6 }, (_, back) => {
    const start = current - back;
    return el("option", { value: start }, `${start}-${String((start + 1) % 100).padStart(2, "0")}${back === 0 ? " (so far)" : ""}`);
  }));
  // Last year's is the one a tax return needs, so it comes first once the year has turned.
  year.value = String(current - 1);
  const button = el("button", { type: "button" }, "Download");
  button.onclick = async () => {
    button.disabled = true;
    try {
      const whose = isStaff() ? `&customerId=${customer.id}` : "";
      await download(`/api/accounts/interest-certificate?year=${year.value}${whose}`, `interest-certificate-${year.value}.pdf`);
    } catch (error) {
      toast(error.message, "error");
    }
    button.disabled = false;
  };
  return el("p", { class: "notify-row" },
    el("span", {}, el("strong", {}, "Interest certificate"), isStaff() ? " for a tax return, financial year " : " for your tax return, financial year "),
    el("span", { class: "button-row" }, year, button));
}

/* ---------- Bill payments ---------- */

const BILLER_CATEGORIES = [["ELECTRICITY", "Electricity"], ["GAS", "Gas"], ["WATER", "Water"], ["PHONE", "Phone"],
  ["INTERNET", "Internet"], ["INSURANCE", "Insurance"], ["SCHOOL", "School"], ["OTHER", "Other"]];
const billerCategory = (value) => BILLER_CATEGORIES.find(([key]) => key === value)?.[1] ?? "Other";

/** { billers, payments } for a customer's page, or undefined when they can't be loaded. */
async function fetchBills(customerId) {
  try {
    const [billers, payments] = await Promise.all([api("/api/billers"), api(`/api/bill-payments?customerId=${customerId}`)]);
    return { billers, payments };
  } catch {
    return undefined;
  }
}

/** The accounts bills can be paid from: rupee ones. */
const billAccounts = () => state.accounts.filter((account) => (account.currency ?? "INR") === "INR");

/** The last bills paid, and for customers a way to pay one or pay the same one again. */
function billsSection() {
  const bills = state.bills;
  if (bills === undefined) return [];
  const active = bills.billers.filter((biller) => biller.active);
  if (!active.length && !bills.payments.length) return []; // Staff haven't added any billers.
  const canPay = !isStaff() && active.length > 0 && billAccounts().length > 0;
  const rows = bills.payments.map((payment) => el("tr", {},
    el("td", {}, el("span", {}, payment.biller), el("small", { class: "muted block" }, payment.reference)),
    el("td", { class: "right number" }, moneyFormat.format(payment.amount)),
    el("td", {}, dateFormat.format(new Date(payment.paidAt)), el("small", { class: "muted block" }, `from ${payment.accountNumber}`)),
    el("td", { class: "right" }, canPay && payment.billerActive
      ? el("button", { type: "button", "aria-label": `Pay ${payment.biller} again`, onclick: () => openPayBill(payment) }, "Pay again") : null)));
  return [
    el("div", { class: "panel-head spaced-top" },
      el("h3", {}, "Bills"),
      canPay ? el("button", { type: "button", onclick: () => openPayBill() }, "Pay a bill") : null),
    rows.length
      ? el("div", { class: "table-wrap" }, el("table", {},
          el("thead", {}, el("tr", {},
            el("th", { scope: "col" }, "Paid to"),
            el("th", { scope: "col", class: "right" }, "Amount"),
            el("th", { scope: "col" }, "When"),
            el("th", { scope: "col", class: "right" }, ""))),
          el("tbody", {}, ...rows)))
      : el("p", { class: "empty" }, isStaff() ? "No bills paid." : "No bills paid yet. Pay electricity, phone and other bills straight from your account."),
  ];
}

/** again: a past payment to fill the form from; the amount is left to type, since bills differ. */
function openPayBill(again = null) {
  const biller = el("select", { name: "billerId" }, ...BILLER_CATEGORIES.flatMap(([category, label]) => {
    const billers = state.bills.billers.filter((one) => one.active && one.category === category);
    return billers.length ? [el("optgroup", { label }, ...billers.map((one) => el("option", { value: one.id }, one.name)))] : [];
  }));
  const referenceLabel = el("span", {});
  const reference = el("input", { name: "reference", autocomplete: "off", maxlength: "30", required: "" });
  const showLabel = () => {
    referenceLabel.textContent = state.bills.billers.find((one) => String(one.id) === biller.value)?.referenceLabel ?? "Reference";
  };
  biller.onchange = showLabel;
  if (again) {
    biller.value = String(again.billerId);
    reference.value = again.reference;
  }
  showLabel();
  const account = el("select", { name: "accountId" }, ...billAccounts().map((one) =>
    el("option", { value: one.id, selected: one.id === again?.accountId ? "" : null },
      `${accountName(one)} ${one.accountNumber} (${moneyFormat.format(one.available ?? one.balance)})`)));
  openFormDialog("Pay a bill", "The money leaves your account straight away and counts towards your daily transfer limit. Check the number on your bill first.", [
    el("label", {}, "Who to pay", biller, fieldError("billerId")),
    el("label", {}, referenceLabel, reference, fieldError("reference")),
    el("label", {}, "Amount", el("input", { name: "amount", inputmode: "decimal", autocomplete: "off", placeholder: "0.00", required: "" }), fieldError("amount")),
    el("label", {}, "Pay from", account, fieldError("accountId")),
  ], "Pay", async (form) => {
    const paid = await api("/api/bill-payments", {
      method: "POST",
      body: {
        accountId: Number(form.elements.accountId.value),
        billerId: Number(form.elements.billerId.value),
        reference: form.elements.reference.value.trim(),
        // As a string, so no cents are lost on the way.
        amount: form.elements.amount.value.trim().replace(/,/g, ""),
      },
    });
    toast(`Paid ${moneyFormat.format(paid.amount)} to ${paid.biller}.`);
    await selectCustomer(state.customer.id);
  });
}

const fieldError = (name) => el("span", { class: "field-error", "data-error-for": name });

/** A dialog with one form, made when it is needed and thrown away when it closes. action gets the form. */
function openFormDialog(title, message, fields, submitLabel, action) {
  const dialog = el("dialog", {});
  const form = el("form", { method: "dialog", novalidate: "" },
    el("h2", {}, title),
    message ? el("p", { class: "muted" }, message) : null,
    el("p", { class: "form-error", "data-form-error": "", hidden: "" }),
    ...fields,
    el("div", { class: "actions" },
      el("button", { type: "button", onclick: () => dialog.close() }, "Cancel"),
      el("button", { type: "submit", class: "primary" }, submitLabel)));
  form.onsubmit = (event) => {
    event.preventDefault();
    submitDialog(dialog, form, () => action(form));
  };
  dialog.append(form);
  dialog.addEventListener("close", () => dialog.remove());
  document.body.append(dialog);
  dialog.showModal();
}

/** Staff: the billers customers can pay. Turned off rather than deleted, since past payments keep them. */
async function openBillers() {
  let billers;
  try {
    billers = await api("/api/billers");
  } catch (error) {
    toast(error.message, "error");
    return;
  }
  const dialog = el("dialog", { class: "rates-dialog" });
  const edit = (biller) => {
    dialog.close();
    openBillerForm(biller);
  };
  const toggle = async (biller) => {
    try {
      await api(`/api/billers/${biller.id}`, { method: "PUT", body: { ...biller, active: !biller.active } });
      toast(biller.active ? `${biller.name} can't be paid any more.` : `${biller.name} can be paid again.`);
      dialog.close();
      openBillers();
    } catch (error) {
      toast(error.message, "error");
    }
  };
  dialog.append(
    el("h2", {}, "Billers"),
    el("p", { class: "muted" }, "The companies customers can pay from their account. Turning one off stops new payments; past ones stay."),
    billers.length ? el("ul", { class: "pot-list" }, ...billers.map((biller) => el("li", { class: "pot" },
      el("div", { class: "goal-head" },
        el("strong", {}, biller.name),
        el("div", { class: "button-row manager-only" },
          el("button", { type: "button", onclick: () => edit(biller) }, "Change"),
          el("button", { type: "button", onclick: () => toggle(biller) }, biller.active ? "Turn off" : "Turn on"))),
      el("p", { class: "muted" }, `${billerCategory(biller.category)} · ${biller.referenceLabel}${biller.active ? "" : " · off"}`))))
      : el("p", { class: "empty" }, "No billers yet. Customers see Bills once there is one."),
    el("div", { class: "actions" },
      el("button", { type: "button", onclick: () => dialog.close() }, "Close"),
      el("button", { type: "button", class: "primary manager-only", onclick: () => edit(null) }, "Add a biller")));
  dialog.addEventListener("close", () => dialog.remove());
  document.body.append(dialog);
  dialog.showModal();
}

function openBillerForm(biller) {
  openFormDialog(biller ? `Change ${biller.name}` : "Add a biller", null, [
    el("label", {}, "Name", el("input", { name: "name", maxlength: "60", autocomplete: "off", required: "", value: biller?.name ?? "" }), fieldError("name")),
    el("label", {}, "Kind", el("select", { name: "category" }, ...BILLER_CATEGORIES.map(([value, label]) =>
      el("option", { value, selected: biller?.category === value ? "" : null }, label))), fieldError("category")),
    el("label", {}, "What its bills call the customer's number", el("input", { name: "referenceLabel", maxlength: "40", autocomplete: "off", required: "", value: biller?.referenceLabel ?? "Consumer number" }), fieldError("referenceLabel")),
  ], "Save", async (form) => {
    await api(biller ? `/api/billers/${biller.id}` : "/api/billers", {
      method: biller ? "PUT" : "POST",
      body: {
        name: form.elements.name.value.trim(),
        category: form.elements.category.value,
        referenceLabel: form.elements.referenceLabel.value.trim(),
        active: biller?.active ?? true,
      },
    });
    toast("Biller saved.");
    openBillers();
  });
}
