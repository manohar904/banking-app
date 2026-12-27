# Banking application

A small banking system made of four services. Each one is built from its own Gradle module and runs
in its own container.

| Service            | Port | Owns                                              | Database         |
|--------------------|------|---------------------------------------------------|------------------|
| `gateway`          | 8080 | The web UI, browser sessions and CSRF protection  | none             |
| `customer-service` | 8081 | Customer records                                  | `bank_customers` |
| `account-service`  | 8082 | Accounts, balances and the ledger                 | `bank_accounts`  |
| `auth-service`     | 8083 | Sign-in accounts and passwords                    | `bank_auth`      |

`common` is a shared library, not a service.

## Running it

```
docker compose up -d --build
```

Then open https://localhost:8443 (http://localhost:8080 sends you there). To create the first staff
login, set `BANK_ADMIN_EMAIL` and `BANK_ADMIN_PASSWORD` (12 characters or more) first.

The certificate comes from the stack's own certificate authority, which your browser does not know,
so it warns the first time. Either accept the warning for localhost, or trust the authority on this
computer:

1. Save its certificate: `docker run --rm -v pract_certs:/c alpine cat /c/ca/ca.crt > bank-ca.crt`
2. Double-click `bank-ca.crt`, choose **Install Certificate**, **Current User**, then **Place all
   certificates in the following store**, **Trusted Root Certification Authorities**. Edge and
   Chrome then trust the bank's pages; Firefox has its own list under Settings → Certificates.

Trusting it means your computer accepts anything signed with the authority's key, which only the
`certs` step holds. Remove it again from **Manage user certificates** (`certmgr.msc`) if you delete
the stack.

To run a service from the IDE or Gradle instead, start the database, Kafka and Redis with
`docker compose up -d customer-migrate account-migrate auth-migrate kafka-1 kafka-2 kafka-3 redis`,
then `.\gradlew.bat :customer-service:bootRun`, and likewise for the others.

## How a request travels

The browser only ever talks to the gateway, which is the only service with a published port.

1. The gateway checks the session and CSRF token. Passwords are checked by `auth-service`, but the
   session is held by the gateway.
2. It forwards `/api/**` to the service that owns the data, with a 60-second signed token saying who
   is calling. Cookies and caller-supplied `Authorization` headers are not forwarded.
3. That service decides what the caller may do, so the access rules sit next to the data.

Services call each other on `/internal/**`, which requires a token with the `SERVICE` role and which
the gateway does not route.

There is no shared secret for these tokens. The gateway and each service make their own key pair when
they start, keep the private half to themselves, and publish the public half at
`/.well-known/internal-jwks.json`. A token is checked with the key of whoever it says issued it, and:

- a token for a person is only accepted from the gateway, and
- a service token can only name the service that signed it.

So a service that is broken into can call the others as itself, but cannot act as a person, as staff,
or as another service. Restarting a part gives it a new key; the others fetch it the first time they
see a token signed with it.

### HTTPS between the parts

Every call between the gateway and the services, and every fetch of a public key, is HTTPS. The
`certs` step makes the stack's own certificate authority on first start, and a certificate for each
part, kept in the `certs` volume. Each part sees only its own key; the authority's key never leaves the
`certs` step. Internal calls trust only that authority, so a certificate from anywhere else is
refused; email still uses the usual public ones. Certificates last about two years and are renewed on
the next start once fewer than 30 days are left.

- The services answer only HTTPS. Their health checks and Prometheus use it too.
- The gateway serves browsers over HTTPS on 8443; plain HTTP on 8080 only redirects there. Its
  session cookie is sent over HTTPS only. It sends no HSTS header: for `localhost` that would cover
  every port, including Kibana and Grafana, which are plain HTTP. Its public key and metrics are on
  its private management port (8090), also HTTPS, and the services fetch the key from there.
- To start over with new certificates, remove the volume: `docker compose down` and then
  `docker volume rm pract_certs`.
- Kafka is encrypted too inside the Docker network (`kafka-1:9092` and so on), also between its
  brokers. The ports published to this computer alone (9094 to 9096), for running a service from the
  IDE, are not: that traffic never leaves it.
- Elasticsearch answers only HTTPS, so Kibana, Logstash and Grafana use it too. In a browser it is
  https://localhost:9200, which warns about the certificate because the browser does not know the
  stack's authority.
- PostgreSQL accepts network connections only over TLS (`postgres/pg_hba.conf`). The services, the
  migration steps, `db-init` and the backups all check its certificate. Its health check uses the
  local socket inside the container.
- Redis accepts only TLS. The gateway's sessions use it, trusting only the stack's authority.
- Tests and `bootRun` use plain HTTP, as before. A service run from the IDE still reaches PostgreSQL
  on port 5432: the driver uses TLS by itself when the server offers it. The gateway needs the
  authority's certificate to reach Redis. Save it with
  `docker run --rm -v pract_certs:/c alpine cat /c/ca/ca.crt > ca.crt` and start the gateway with
  `SPRING_DATA_REDIS_SSL_BUNDLE=internal` and
  `SPRING_SSL_BUNDLE_PEM_INTERNAL_TRUSTSTORE_CERTIFICATE=file:ca.crt`.

So everything that travels between the parts of the bank, and between the browser and the bank, is
encrypted. Kibana, Grafana and Prometheus are still plain HTTP, but only reachable from this computer.

## What replaced the shared database

The services cannot share a transaction or a foreign key, so these rules are now enforced in code.

| Rule                                     | How it works now                                                                 |
|------------------------------------------|----------------------------------------------------------------------------------|
| An account belongs to a real customer    | `account-service` asks `customer-service` before opening one.                    |
| A customer with accounts can't be deleted | Deleting first *retires* the customer in `account-service`. That is refused if they have accounts, and it blocks new ones, under a lock shared with opening an account. |
| Deleting a customer removes their login  | `customer-service` retires them, deletes the login, then deletes the row. Each step can be repeated, so a failed delete can just be retried. |
| A login's email matches the customer's   | `customer-service` updates the login inside its own transaction, and rolls back if that is refused. |

### Known gaps

The monolith could not get into these states:

- If `auth-service` applies an email change but its answer is lost, or the customer's commit then fails,
  the login has the new email and the customer the old one. Saving the customer again repairs it.
- A delete that fails part-way leaves a customer who is retired, and perhaps without a login, until it is retried.
- Setting a login while the same customer is being deleted can leave a login with no customer. It can
  sign in, but sees no data.
- A write sent without an `Idempotency-Key` that gets no answer may or may not have been applied, and
  sending it again could apply it twice. The web page always sends a key; other API clients should too.

### Sending a write again safely

Add an `Idempotency-Key` header, any value of up to 100 letters, digits or `_ . : -`, new for each
change. A UUID is ideal. If a request with a key gets no answer, send exactly the same request with
the same key: it is carried out at most once, and a repeat gets the first answer back, marked
`Idempotent-Replayed: true`.

- The service that owns the data stores the key and its answer in the same database transaction as
  the change, so the two can't disagree. A repeat sent while the first is still running waits for it.
- Only successful answers are kept. A failure changed nothing, so the same key can be used again, for
  example after a 409, or once there is enough money.
- The same key with a different request gets a 422. Keys belong to the person using them and are
  forgotten after 24 hours; a repeat after that is carried out again.
- The web page sends a key with every write, and sends it again by itself, up to twice, when no answer
  comes back.

### Transfers

Staff can move money between any two accounts with `POST /api/accounts/{id}/transfer`, giving the
destination's 12-digit account number. Both balances and both ledger entries change in one database
transaction, so money is never taken without arriving. Each side gets its own ledger entry
(`TRANSFER_OUT`, `TRANSFER_IN`) and event (`TRANSFER_SENT`, `TRANSFER_RECEIVED`), linked by a transfer id.
Send an `Idempotency-Key` so that a repeat can't move the money twice. If another request changed one
of the accounts at the same moment, the answer is a 409 and nothing was applied.

Customers can send transfers too, but only from their own accounts, and only up to a daily limit:
1000.00 by default, counted over all their accounts from midnight UTC. Set `CUSTOMER_DAILY_TRANSFER_LIMIT`
and `TRANSFER_LIMIT_TIMEZONE` in `.env` to change them. A transfer over the limit gets a 422 saying how
much is left. Transfers staff make have no limit and do not count towards it.
`GET /api/accounts/{id}/transfer-allowance` shows the limit, what the owner has sent today and what is left.
Two transfers sent at the same moment are counted one after the other, so they can't together pass the limit.

**Each customer can have their own limit.** Under **Daily transfer limit** on an account's page, staff give the
account's owner a different limit, for good or **for today only** (it ends at midnight, then the usual one is back),
up to `CUSTOMER_DAILY_TRANSFER_LIMIT_MAX` (50000.00), or put them back on the bank's. A customer can lower their own
limit there, and remove that again, but never raise it: someone who got into their account can't either. A limit for
today only replaces the customer's own lower one for that day, as it is set when they ask for it. A scheduled payment
can be at most the usual limit, not today's. Every change is a `TRANSFER_LIMIT_CHANGED` event: it is in the audit log
and is always emailed to the customer, saying whether staff or they made it. The API is `/api/transfer-limit` in
`account-service` (migration V35): `GET` (`customerId=` for staff), staff `PUT` with
`{"customerId", "limit", "todayOnly"}` and `DELETE ?customerId=`, and the customer's own `PUT /own {"limit"}` and
`DELETE /own`.

**Large transfers need a code.** A transfer a customer sends of 500.00 or more (`TRANSFER_CONFIRM_ABOVE`; 0 turns
this off) to an account that isn't theirs needs a 6-digit code emailed to them, so someone who got hold of their
password would also need their email. The first try sends nothing: it is answered `428` with `confirmationId`,
`sentTo` (the address, partly hidden) and `minutes`, and the app asks for the code and sends the transfer again
with `confirmationId` and `code`. The daily limit, the balance and the destination are checked before a code is
sent. A code is for that one transfer (same account, amount and destination), works once, for 10 minutes and 5
tries, and a customer can ask for 6 an hour. Only a hash is stored (`transfer_confirmations`, migration V31); the
code never goes into events, logs or the audit log (which records `TRANSFER_CODE_SENT` without it).
`customer-service` emails it straight away (`POST /internal/customers/{id}/transfer-codes`), so if mail is down
the customer is told at once and nothing is sent. Transfers to their own accounts, transfers staff send,
scheduled payments and paying money requests never need one.

**New payees are held back at first.** For 24 hours (`NEW_PAYEE_COOLING_OFF_HOURS`; 0 turns it off) after a
customer first pays an account, or saves it as a payee, they can send it at most 250.00 in total
(`NEW_PAYEE_LIMIT`) from the app. A transfer over that gets a 422 saying how much is left and when they can send
more. Someone who took over the sign-in, or talked the customer into paying a stranger, can't empty the account
in one go, and the customer has time to notice the emails. Saving a payee starts the clock, so a payee saved a
day ahead can be paid in full. The customer's own accounts and joint accounts they hold are never new; staff
transfers, scheduled payments and paying money requests are not held back. It is worked out from the ledger and
the payees, with no table of its own. (So a first payment of 300.00 or more to a new account, which flags it,
now only happens through those other routes.)

### Audit log

Every change that produces an event also gets an `audit_log` row saying who did it, in the same database
transaction as the change. Actions that fail leave no row. Staff can read each service's log, newest first,
at `/api/accounts/audit`, `/api/customers/audit` and `/api/auth/audit`; add `actorUserId=` or `targetId=` to
filter. Events carry `actorUserId` and `actorRole` too, so Kibana shows all three services together.

In the app, staff can use the **Audit log** button, which shows one service's log at a time with email
addresses instead of user ids.

Database triggers refuse to change or remove entries, which stops mistakes and application bugs, but
not someone with full control of the database. When one service calls another, such as `customer-service`
removing a login when a customer is deleted, the second service records the actor as `SERVICE`; the first
service's entry says which person started it. Reading records and signing in aren't audited.

### Forgot password

**Forgot password?** on the sign-in page emails a link that works once, for 30 minutes. It uses the
same email account as alerts (`.env`); without one, nothing is sent and `auth-service` logs a warning.
Set `APP_BASE_URL` to the address people reach the app at, because links are built from it.

The answer is the same whether or not the email has an account, the email is sent in the background so
timing doesn't reveal it either, and only a hash of the link is stored. Each address can ask 3 times in
15 minutes. Changing a password or email cancels an outstanding link. Sessions already signed in are not
ended by a reset; they expire after 30 minutes unused.

### Two-step sign-in

Anyone can turn on **Two-step sign-in** from the menu at the top. After the password, they then also
enter a 6-digit code emailed to them, so a stolen password alone isn't enough. Turning it on sends a
code first, which proves their email arrives; turning it off takes their password. It is each person's
choice rather than forced on everyone, so nobody with a wrong or made-up email is locked out.

A code works once, for 10 minutes, and is thrown away after 5 wrong tries; a new sign-in replaces it.
Until the code is entered the sign-in still counts towards the email's limit of 5 attempts in 15 minutes,
so knowing the password doesn't allow unlimited guesses. Only a hash of each code is stored. The session
is only signed in, with a new session id, once the code is right.

Staff using **Set password** for a customer turns it off for them, as the way back in for someone who
lost access to their email; changing a login's email turns it off too. Codes use the same email account
as alerts; if email is later turned off, people with two-step on can sign in with their password alone
(`auth-service` logs a warning), rather than everyone, staff included, being locked out.

### Signed-in devices

**Devices** in the menu lists everywhere the person is signed in: the browser (such as "Safari on
iPhone"), the kind of network with its address ("This computer", "Tailscale", "Local network" or
"Internet"), when it signed in and when it was last used. Any other device can be signed out from
there, or all of them at once with **Sign out all other devices**; the one in use is signed out with
**Sign out** as usual. It is a guide, not proof: a browser can claim to be anything, and there is no
location lookup.

The gateway keeps the list in Redis next to the sessions (`bank:devices:{userId}`), with a device id for
each sign-in. Session ids never leave the gateway; the browser only sees device ids, and one person's
device ids are refused for anyone else. A device drops off the list when it signs out or its session
ends after 30 minutes unused. Sessions from before this was added appear once they sign in again (the
device asking is added straight away).

### Sign-in from a new device

When a customer signs in from a browser they haven't used before, they get an email ("New sign-in to
your account from Chrome on Windows", with the kind of network) and the same message under the bell.
It is sent even with transaction emails turned off, since it may be someone else in the account. Staff
are not told.

The gateway gives each browser a random id in a cookie, `BANK_DEVICE` (HTTP-only, kept for 400 days and
renewed at each sign-in), and after each sign-in sends its SHA-256 hash to `auth-service`, which keeps
the browsers each person has used in `known_devices` and publishes a `NEW_DEVICE_SIGNED_IN` event for a
new one. The cookie signs nobody in. The first browser recorded for a person is not reported, so
nobody hears about their own first sign-in; but browsers in use before this was added each count as
new once, at their next sign-in, as do browsers whose cookies were cleared. Browsers unused for 400
days are forgotten. If `auth-service` can't be asked, the sign-in still goes ahead (the gateway logs a
warning) and no message is sent.

### Sign-in history

**Devices** also has **Recent sign-ins**: the person's last 30 sign-ins, wrong passwords and wrong codes, with the
browser, the kind of network and the time, so they can spot one that wasn't them. Customers and staff each see only
their own. Tries refused by the [sign-in limits](#sign-in-limits) are not listed, so guessing can't fill the list,
and a try with an email nobody has is not kept. Neither is the address. Entries are deleted after 90 days.

`GET /api/auth/sign-ins` in `auth-service`; table `sign_in_history` (auth migration V11). **Download my data**
includes them.

### Transaction emails

Customers get an email for every deposit, withdrawal, transfer and loan payment, unless staff turn it off on the
customer's page. Customers can see the setting but not change it. They use the same email account as alerts
(`.env`); without one, none are sent. Emails show only the last four digits of the account number.

`customer-service` reads the events from Kafka, so email trouble can't affect the transaction itself, and
emails arrive late if Kafka is down. Failed sends are retried for about an hour, a repeated event doesn't
send a second email, and turning this on doesn't email anyone about earlier transactions.

### Monthly summary

On the 1st of each month every customer gets **Your summary for** the month before: for each account they had
by the end of that month, the money in, the money out and the balance at the end of the month, and the totals.
It is an email to customers with transaction emails on, and always a notification in the app. Money out is
what statements count as money out (round-ups to savings included).

A job in `account-service` checks every hour, at 55 past (`bank.monthly-summary.cron`), works through up to
200 customers a run, and records a `MONTHLY_SUMMARY` event per customer (named `customer-<id>` in the audit
log); `monthly_summaries` (migration V28) remembers who has had which month, so a customer hears once even with
two copies of the service or after a restart. A month missed while the service was down is sent when it is
back, but only the latest month: there is no catching up on older ones. When this is first deployed, the
month just gone is sent within the hour.

### Monthly statements by email

A customer can have each month's PDF statements emailed to them: **Monthly statements by email** on their page, off
unless they turn it on. One email on the 1st has the statement of every account they own that was open in the month
before (not joint accounts someone else owns). The first is for the month in which they turn it on. Only the customer
can change it, since it sends account details by email; staff see whether it is on. It is separate from transaction
emails. The PDFs have no password.

A job in `customer-service` checks every hour, at 5 past (`bank.statement-emails.cron`), and gets the PDFs from
`account-service` (`/internal/customers/{id}/statements`). `statement_emails` remembers who has had which month; an
email that fails is tried again hourly for about a day. A month missed while something was down goes out later, but
only the latest month. API: `PUT /api/customers/{id}/statement-emails` (`{"enabled": true}`). Events
`STATEMENT_EMAILS_CHANGED` and `STATEMENTS_EMAILED`. Customer migration V11. Needs the same email settings as
transaction emails.

### Customer notes

Staff can keep **Notes** on a customer's page, such as "Called on 3 Dec about a lost card", so whoever helps them
next knows what happened before. Each shows who wrote it and when; a note can be pinned to the top or removed.
Customers never see them (the API refuses them). Up to 200 per customer, 1,000 characters each; they are removed
with the customer.

The API is `/api/customers/{id}/notes` in `customer-service`, staff only: `GET` lists (pinned first, then newest),
`POST` adds (`text`, `pinned`), `PUT /{noteId}/pinned?pinned=true|false` and `DELETE /{noteId}`. The audit log
records `CUSTOMER_NOTE_ADDED` and `CUSTOMER_NOTE_REMOVED` (named `note-<id>`) but never the text. Migration V9 in
`customer-service`.

### Notifications

Customers also see the same messages in the app: **Notifications** in the menu shows a count of new ones,
and opening it lists the latest 30, newest first, and marks them read. Unlike emails they can't be
turned off and need no email account. Staff have none. They are kept for 90 days and removed with the
customer.

`customer-service` reads the events in its own Kafka consumer group, `notifications`, separate from
the emails, so a slow mail server never holds up the count, and a repeated event shows once. The page
checks for new ones every minute while it is in view, but stops after 25 minutes without anyone
using it, so an open page is still signed out after 30 minutes unused. Only events after this was
added show up.

### Loans

Customers apply for a loan on their page (**Apply for a loan**): an amount from 100.00 to 50,000.00, a
length from 6 to 60 months, the account it is paid into and repaid from, and what it is for. Before
sending, they see the monthly payment and the total cost. Staff decide on the **Loans** tile, or on
the customer's page: approving pays the money into the account straight away; rejecting can give a
reason, which the customer sees. A customer can cancel a request staff haven't decided yet.

The interest rate is fixed for each loan when it is asked for: 9.50% a year, or `LOAN_ANNUAL_INTEREST_RATE`
in `.env`. Changing it only affects new requests. Loans are repaid in equal monthly payments; each first
pays the month's interest on what is still owed, and the last one clears the loan to the cent.

Each payment is taken automatically from the loan's account on its due date, a month after approval and
then monthly. `account-service` looks for due payments every hour, at five past. With too little money in
the account nothing is taken, the loan shows as overdue, the customer gets one email (and the audit log
one `LOAN_PAYMENT_MISSED`) per missed payment, and the next hourly run tries again; a payment more than
a month behind is taken one per run. Taken payments are recorded as done by `SYSTEM`. The customer (or
staff) can also **Pay early**, which moves the next due date a month on, so nothing is taken twice.
**Pay off** repays everything still owed at once, with no fee and no further interest.

Each customer may have one request waiting and up to 3 loans being repaid at once. The money moves
through the account's ledger (`LOAN_PAYOUT`, `LOAN_REPAYMENT`) in the same database transaction as the
loan's own change, and both send a transaction email. An account with a request waiting can't be
deleted. The API is `/api/loans` in `account-service`: `offer` and `quote?amount=&months=` show the
terms; `POST` applies (customers only); `GET` lists (a customer's own, or for staff everyone's, with
`customerId=` and `status=`); `/{id}/approve` and `/{id}/reject` (staff), `/{id}/cancel` (the customer),
and `/{id}/repay` and `/{id}/pay-off`. The audit log and events name loans `loan-<id>`.

### Credit cards

Staff issue a credit card from the customer's page (**Issue card**) with a spending limit of up to
20,000.00. A customer may have 3 open cards. Only the last four digits of a card's number exist: the
bank never needs the rest, so it is never made or stored. Cards are valid to the end of the month four
years after they are issued.

There are no real shops, so staff **record purchases** on the card's page. A purchase adds to what is
owed and is refused if the card is frozen, closed or expired, or over the available credit. The customer
or staff **pay** the card from any of the customer's accounts, up to what is owed; the card and the
account's balance change in one database transaction (the ledger entry is `CARD_PAYMENT`), and with too
little money in the account nothing changes. Either side can **freeze** a card, which stops purchases but
not payments, and unfreeze it: from the card's page, or with the **Freeze** button beside each card in the
list. With two or more active cards, **Freeze all cards** freezes them in one go, for a lost wallet or
phone. The customer gets an email and a notification each time a card is frozen or unfrozen (one for
freezing them all), saying if bank staff did it; these are sent even with transaction emails turned off. Staff can change the limit (never below what is owed) and close a card
once nothing is owed. A customer with an open card can't be deleted.

A card that is lost, stolen or damaged is **replaced** from its page (**Lost or stolen?**), by the
customer or staff. The card keeps its place but gets a new number and a new expiry date (four years on,
as when issued): the old number never works again. What is owed, the limit, statements and activity all
stay with it, so nothing has to be moved and no interest is lost or added. A frozen card comes back
unfrozen, since the number it was frozen for is gone. The card's page lists the numbers it used to have
and why they were replaced (table `card_replacements`). The customer gets an email and a notification
(`CARD_REPLACED`), sent even with transaction emails turned off, telling them to contact the bank if
they did not ask for it. A closed card can't be replaced.

On the first of each month every open or frozen card gets a **statement**: what is owed, a minimum
payment (5% of it, but at least 25.00, or all of it when less is owed) and a due date 21 days later.
When the previous statement wasn't paid in full by the time the next is made, a month's interest
(`CARD_ANNUAL_INTEREST_RATE`, 19.90% a year by default, divided by 12) is added on the part still
unpaid, as an `INTEREST` entry in the card's activity. Purchases made since the last statement carry no
interest until the next one. Interest can take what is owed past the limit; purchases are then refused
until it is paid down. A job checks every hour (at a quarter past) for cards with a statement due, so
statements missed while the service was down are made when it starts again, one month per run. The
card's page lists its statements and whether each was paid in full, the minimum was paid, or is overdue.

When a purchase takes what is owed to 80% of the limit (`CARD_LIMIT_WARNING_PERCENT`), the customer
gets an email warning them. They are warned once per crossing: only after paying back below 80% does
another crossing warn again. A purchase that would go over the limit is refused, as before.

Every purchase earns **cashback**: `CARD_CASHBACK_PERCENT` percent of it (1.00 by default, 0 turns it off),
dropping part-cents. On the first of each month what was earned in the months before is paid into the
customer's oldest checking account, or the one picked under **Cashback** on the card's page, as a `CASHBACK`
entry with a transaction email. The page shows what is waiting and what has been paid. A job checks every
hour, at 40 past; cashback is paid once, and a closed card still gets what it had earned. With no account to
pay into, it waits. Purchases from before this was added earn nothing. Table `card_cashback` (migration V32).
API: `GET` and `PUT /api/cards/{id}/cashback` (`{"accountId"}`), for the customer and staff.

Purchases, payments and statements with something owed send a transaction email. The API is `/api/cards`
in `account-service`: `POST` issues (staff); `GET` lists a customer's cards (`customerId=` for staff);
`/{id}`, `/{id}/transactions`, `/{id}/statements` and `/{id}/replacements` read; `/{id}/purchases`, `/{id}/limit` and `/{id}/close` are for staff;
`/{id}/payments`, `/{id}/freeze`, `/{id}/unfreeze`, `/{id}/replace` (`{"reason": "LOST"|"STOLEN"|"DAMAGED"}`) and `POST /freeze-all` (`customerId=` for staff) for both. The audit log and events name cards
`card-<id>`, and keep shop names out.

### Downloadable statements

Customers (and staff) can download statements as PDF files from the app:

- **Accounts:** on an account's page, pick a month and press **Download PDF**. The statement shows the
  balance at the start of the month, every entry in it, money in and out, and the balance at the end (or
  now, for the month still going). Months start at midnight in `TRANSFER_LIMIT_TIMEZONE`. Only months the
  account was open can be picked. API: `GET /api/accounts/{id}/statement?month=YYYY-MM` (no `month` means
  this one).
- **Accounts, for spreadsheets:** **Download CSV** next to it gives the same month's entries as a CSV
  file that opens in Excel, Numbers or Google Sheets: one line per entry with date, time, description,
  money out, money in and balance. Amounts are plain numbers (`1234.50`) so they can be added up; the file
  is UTF-8 with a byte order mark and CRLF line ends, and text a spreadsheet would run as a formula is
  kept as text. API: `GET /api/accounts/{id}/statement.csv?month=YYYY-MM`.
- **Accounts, for the year:** pick a year and press **Download year-end statement** for one PDF covering the
  whole year (or the year so far): the balance at the start and end, money in, money out and interest earned,
  then a line per month with the same figures and the balance at its end. Useful for tax returns. The last
  seven years the account was open can be picked, last year first. API:
  `GET /api/accounts/{id}/statement/year?year=YYYY`.
- **One transfer:** **Receipt** beside a transfer in an account's list saves a one-page PDF to show someone:
  a reference (the same on the sender's and the receiver's receipts), the date and time, the amount and both
  account numbers. It names only the person on this side and never shows a balance. API:
  `GET /api/accounts/{id}/transactions/{transactionId}/receipt`.
- **Credit cards:** each statement in a card's list has a **PDF** button. The PDF lists every purchase,
  payment and interest charge since the statement before, adding up from what was owed then to what is
  owed now, with the minimum payment and due date. API: `GET /api/cards/{id}/statements/{statementId}/pdf`.

Only the account's owner and staff can download a statement. The customer's name comes from
`customer-service`; if it can't be reached the statement is still made, without the name. Cards show
only their last four digits. The PDFs are made when asked for (OpenPDF, built-in fonts only) and are
not stored.

### Money in and out

Each account's page shows a bar chart of money in and money out for each of the last 12 months (6 on a
phone), from the month the account was opened. Hovering a month shows its totals and the balance at its
end, and **Show as a table** lists the same figures. Interest, loans paid in and transfers received count
as money in; withdrawals, transfers sent, loan repayments and card payments as money out. Months start at
midnight in `TRANSFER_LIMIT_TIMEZONE`. API: `GET /api/accounts/{id}/summary?months=12` (1 to 24), oldest
month first. The two colours were checked for colour-blind separation and contrast in light and dark mode.

### Searching transactions

**Search transactions** above an account's list narrows it by who (a saved payee's name, one of the
customer's other accounts such as "savings", or all or part of an account number), what (money in or out,
transfers sent or received, deposits, withdrawals, card payments, loans, interest), a date range and an
amount range. Every filter is optional and they all have to match; the pages and the count cover only the
matches. Names are turned into account numbers in the browser, because the ledger only holds numbers.

API: `GET /api/accounts/{id}/transactions` takes `direction=IN|OUT`, `type=` (repeatable), `from=` and
`to=` (days in `TRANSFER_LIMIT_TIMEZONE`, both included), `minAmount=`, `maxAmount=` and `accountNumber=`
(repeatable, up to 20; part of a number matches). A filter that can never match, such as a start date after
the end date, is a 400. Without any of them the list is the full history, as before.

### Savings interest

Savings accounts earn interest at `SAVINGS_ANNUAL_INTEREST_RATE` percent a year (3.00 by default). It is
worked out on each day's closing balance (balance x rate / 365 per day, from the day the account was
opened) and paid into the account on the first of each month for the month before, as an `INTEREST`
entry. Part-cents are dropped, and a month that earns less than a cent pays nothing. Days start at
midnight in `TRANSFER_LIMIT_TIMEZONE`. Changing the rate applies from the next payment.

A job checks every hour (at 45 past). A new savings account gets its first payment day the first time the
job sees it; existing ones were given the first of next month when this was added. If the service was down
over the first of a month, the missing months are paid one per run. Each payment sends a transaction
email, and the account page shows the rate and the next payment day. Checking accounts earn nothing.

### Overdrafts

Staff can give a checking account an **Overdraft** on its page: a limit up to 5,000.00
(`bank.overdraft.max-limit`); 0 removes it. The balance may then go down to minus the limit, and the balance
card shows what is available counting it. A limit can't be cut below what is already owed, nor removed while
the account is overdrawn. The customer is told when it is set, changed or removed, and sees the limit, the
rate and an **Overdrawn** badge on the account's page. Only checking accounts can have one.

Interest is charged on the 1st of each month for the month before, at `OVERDRAFT_ANNUAL_INTEREST_RATE` percent
a year (19.90 by default) on each day's overdrawn closing balance, the way savings interest is paid: part-cents
are dropped and under a cent is not charged. It is a ledger entry of its own, `OVERDRAFT_INTEREST`, which counts
as money out in statements (category Loans and cards) but not as spending for alerts and budgets, and sends a
transaction email. Interest may take the balance past the limit, as a bank charge would. A job checks every
hour, at 50 past; `overdraft_interest_months` makes each month charged once. Round-ups never take an account
into its overdraft.

Balances may now be negative, but the database still refuses it on an account without an overdraft (migration V30);
the application keeps withdrawals within the limit. Interest owed after an overdraft was removed is taken only
as far as the balance goes. The API is `PUT /api/accounts/{id}/overdraft` (`{"limit": "500.00"}`),
staff only; accounts carry `overdraftLimit`, and `annualInterestRate` on a checking account is the overdraft
rate (only when it has an overdraft).

### Round-ups

A checking account can round each payment out up to the next 1, 5 or 10 and move the change to one of
the same customer's savings accounts: a 12.35 withdrawal rounded up to the next 1 moves 0.65. On the
checking account's page, **Turn on round-ups** picks the savings account and the amount; the card then
shows what was saved this month and in total, with **Change** and **Turn off**. Withdrawals, transfers
out, card payments and loan repayments (scheduled and automatic ones too) are rounded up, in the same
database transaction as the payment. Whole amounts, and payments into the chosen savings account itself,
move nothing. If there isn't enough money left for the change, the payment goes through and nothing is
moved: a round-up never stops a payment.

Each round-up is a pair of ledger entries like a transfer's (`ROUND_UP_OUT` and `ROUND_UP_IN`, sharing a
transfer id), shown as "Round-up to savings ..." and "Round-up from ...". Statements and the money in
and out chart count them; spending alerts don't (they are saved, not spent), and they don't use up the
daily transfer limit. Each one records a `ROUND_UP_SAVED` event for the audit log but sends no email.
The account's owner and staff can set them up.

API: `GET /api/accounts/{id}/round-up` (204 when off), `PUT /api/accounts/{id}/round-up` with
`{"savingsAccountId", "roundTo"}` (1, 5 or 10), and `DELETE /api/accounts/{id}/round-up`.

### Auto-sweep

A checking account can keep a chosen amount and move the rest to savings by itself. On the account's page, **Turn on
auto-sweep** picks the savings account (one of the same customer's) and the amount to keep; the card then shows what
was moved this month and in total, with **Change** and **Turn off**. Once a day, normally just after midnight, what
is over that amount moves; the first time is the day after it is turned on or changed. Less than 1.00 over is left
alone, and an overdraft is never used.

Each sweep is a pair of ledger entries (`SWEEP_OUT` and `SWEEP_IN`, sharing a transfer id). As with round-ups,
statements count them, spending alerts and the daily transfer limit don't. Each sends a transaction email. Rupee
accounts only. API: `GET`, `PUT` (`{"savingsAccountId", "keepAmount"}`) and `DELETE /api/accounts/{id}/sweep`.
Migration V42 adds `auto_sweeps`.

### Dormant accounts

An account with no money in or out for 24 months (`DORMANT_AFTER_MONTHS`) is marked dormant, once a night. Money can
still come in and interest is still paid, but nothing can be taken out: not by the customer, by staff or by automatic
payments. The customer is always emailed. Staff press **Reactivate** on the account's page once they have made sure
it is the customer asking, and the customer is emailed again. A payment coming in does not reactivate it.

Interest and cashback, which the bank pays by itself, don't count as use. An account with a loan or loan request, a
scheduled payment, a fixed or recurring deposit, or pocket money paid from it is never marked.

API: `POST /api/accounts/{id}/reactivate`, staff only; accounts carry `dormantSince`. Events `ACCOUNT_DORMANT` and
`ACCOUNT_REACTIVATED`. Migration V45.

### Nominees

An account's owner can name up to four people to receive the money in it if they die, each with a relationship and a
share; the shares add up to 100%. **Nominees** is on the account's page. Staff see them but can't change them, and
joint holders don't see them. It is a record for the bank to act on: nothing is paid out by itself. The owner is
always emailed when they change, without the names.

API: `GET` and `PUT /api/accounts/{id}/nominees` (`{"nominees": [{"name", "relationship", "sharePercent"}]}`; an empty
list removes them). Event `NOMINEES_CHANGED` with only how many there are. Migration V46 adds `account_nominees`.
**Download my data** includes them.

### Account nicknames

Any account can be given a name of up to 30 characters, such as "Bills" or "Rainy day". On the account's
page, **Name this account** (or **Rename**) opens a form; leaving it empty or pressing **Remove name**
takes the name away. The name then shows instead of the account type in the account list, the account's
heading, every account picker (transfers, loans, cards, scheduled payments, money requests), transfers
between the customer's own accounts in the history, and the "Who" box of the transaction search. The
account's owner and staff can set one. The name stays out of events, like other free text.

API: `PUT /api/accounts/{id}/nickname` with `{"nickname"}` and `DELETE /api/accounts/{id}/nickname`;
both answer with the account, whose `nickname` is null when it has none.

### Spending categories

Each payment out of an account (withdrawals, transfers out, loan repayments and card payments) has a
category: Groceries, Bills, Transport, Eating out, Shopping, Entertainment, Health, Home, Travel, Cash,
Savings, Loans and cards, Gifts or Other. Until the customer picks one, the category comes from the
payment's type: loan and card repayments are *Loans and cards*, withdrawals *Cash*, round-ups and
transfers to the customer's own accounts *Savings*, and anything else is *Not sorted*. Under **Transactions** each payment
out has a small button with its category; it opens a form to pick another, or **Reset** to go back to
the worked-out one. **Spending by category** on the account page shows a month's money out per
category, biggest first, with a month picker, a hover tooltip (share and number of payments) and a
table view. The ledger itself is never changed: picks are kept in `transaction_categories`. The
account's owner and staff can set them. No events are recorded for them.

API: `GET /api/accounts/{id}/categories?month=YYYY-MM` (this month when left out),
`PUT /api/accounts/{id}/transactions/{transactionId}/category` with `{"category"}` and
`DELETE` on the same path. Transaction lists and searches carry each payment out's `category`.


### Category budgets

Each account can have a monthly budget per spending category, such as Eating out 200.00. The
**Budgets** card under Spending by category shows this month's spending against each one with a
progress bar, what is left, and **Change** and **Remove**. Spending is what the category chart counts:
the customer's own picks, or the category worked out from each payment's type. When a category reaches
80% of its budget the customer gets a `BUDGET_NEARLY_USED` email and notification, and when it goes over,
`BUDGET_PASSED`; each once a month, sent even with transaction emails turned off (they were asked for).
Changing a budget's amount lets them be sent again that month. Budgets are checked after every payment
out (at the same moments as spending alerts) and when a payment is moved into another category. Nothing
is ever stopped. The account's owner and staff can set them.

API: `GET /api/accounts/{id}/budgets`, `PUT /api/accounts/{id}/budgets/{category}` with `{"amount"}`, and
`DELETE /api/accounts/{id}/budgets/{category}`.

### Staff dashboard

Staff have a **Dashboard** tile on the welcome screen: the bank at a glance. **Needs looking at** shows open
flagged payments, loan requests and help requests waiting (each with a word, not only colour, when there are
some) and overdrawn accounts; **Held, lent and owed** shows customers, accounts (opened this month, joint), money
in checking and savings accounts (and how much is in pots), what is still owed on loans and on cards. **The last
14 days** lists money in and out over all accounts each day and how many transfers customers sent. Figures are
worked out when the page is opened; **Refresh** reloads them.

`GET /api/dashboard` in `account-service` (staff only) gives the account, loan, card and flag figures; the page
gets the number of customers and waiting help requests from `customer-service`'s own lists.

### Interest and fee report

Staff have an **Interest and fees** tile: for a year (this year so far, or one of the nine before), month by month,
the interest the bank paid on savings and the interest it took on overdrafts, loans (the interest part of each
repayment) and credit cards, what it took in, and the net (taken in less paid out), with a total row. **Download
CSV** gives the same table for a spreadsheet. It is worked out from the ledgers when asked for, with months
starting at midnight in `TRANSFER_LIMIT_TIMEZONE`.

The API is `GET /api/reports/interest-and-fees?year=YYYY` and `/api/reports/interest-and-fees.csv?year=YYYY` in
`account-service`, staff only.

### Suspicious activity flags

Every transfer a customer sends (by hand, scheduled, or paying a money request) is checked against three
rules once it has gone through. A match is recorded in `payment_flags` for staff, and the customer gets
a "Was this you?" email and notification (`PAYMENT_FLAGGED`), sent even with transaction emails off. The
message doesn't say which rule matched. Nothing is ever stopped. Transfers between a customer's own
accounts and transfers staff send are never checked. The rules, each set in `.env`:

| Reason | When | Setting (default) |
| --- | --- | --- |
| Large amount | at least this much, or 5 times the customer's average transfer over 90 days (from at least 3) when that is at least 200.00 | `FLAG_LARGE_AMOUNT` (750.00), `FLAG_TIMES_USUAL` (5), `FLAG_RELATIVE_MINIMUM` (200.00) |
| New payee | a first payment of at least this much to an account the customer has never paid | `FLAG_NEW_PAYEE_AMOUNT` (300.00) |
| Rapid | this many transfers within this many minutes, flagged once per burst | `FLAG_RAPID_COUNT` (5), `FLAG_RAPID_MINUTES` (10) |

Keep the amounts under the daily transfer limit, or they can never match. Staff open **Flagged payments**
on the welcome screen: open flags first, with the customer (click to open their page), the amount, both
account numbers and why it was flagged. **Looks fine** or **Fraud** records the outcome with an optional
note (`PAYMENT_FLAG_REVIEWED` in the audit log, without the note). Marking fraud only records it: freezing
cards and changing the password are done as usual.

API (staff only): `GET /api/payment-flags?status=OPEN|LOOKS_FINE|FRAUD&customerId=`, and
`POST /api/payment-flags/{id}/review` with `{"outcome": "LOOKS_FINE" | "FRAUD", "note"}`.

### Disputes

A customer can **Report a problem** beside a card purchase or a transfer they sent to someone else, up to 120 days
after it: it wasn't them, the amount is wrong, nothing arrived, they were charged twice, or something else, with
optional details. It then shows under **Reported payments** on their page. Each payment can be reported once.

Staff open **Disputes** on the welcome screen (the dashboard counts the ones waiting) and either **Refund** the whole
payment or choose **Don't refund**, which needs an answer the customer can read. Either way it is decided once.

- The bank pays the refund. Whoever received the money keeps it.
- A transfer's refund goes back to the account it left, as a `REFUND` entry.
- A purchase's refund first lowers what is owed on the card (a `REFUND` entry in its activity, which counts towards
  paying a statement). If less is owed than the refund, the rest goes into the account the card's cashback goes to.
  With no account to pay into, the refund is refused until one is opened, and nothing changes.
- A refunded purchase loses its cashback, unless that was already paid.

The customer is emailed and notified when a report is received (`DISPUTE_OPENED`) and decided (`DISPUTE_RESOLVED`),
even with transaction emails off. What they wrote and the bank's answer stay out of events and emails. A flagged
payment (above) is not a dispute: marking one as fraud refunds nothing. Table `disputes` (migration V34).

API: `GET /api/disputes` (a customer's own; staff can add `status=OPEN|REFUNDED|REJECTED` and `customerId=`),
`POST /api/disputes` (customers: `{"kind": "CARD"|"TRANSFER", "transactionId", "reason", "details"}`), and
`POST /api/disputes/{id}/resolve` (staff: `{"outcome": "REFUNDED"|"REJECTED", "answer"}`).

### Savings goals

A savings account can have one goal: what it is for ("Holiday", up to 40 characters), an amount and,
if wanted, a date to reach it by. On the account's page, **Set a goal** opens a form; the goal then shows
the balance against the amount with a progress bar, what is left to save, and with a date, how much to
save each month (this month included, rounded up to the cent). Progress is simply the account's balance,
so deposits, transfers and interest all count straight away. **Change** and **Remove** edit or drop it;
removing a goal moves no money. The account's owner and staff can set one; deleting the account removes it.

API: `GET /api/accounts/{id}/goal` (204 when there is none), `PUT /api/accounts/{id}/goal` with
`{"name", "targetAmount", "targetDate"}` (the date is optional and cannot be in the past), and
`DELETE /api/accounts/{id}/goal`. Only savings accounts can have one.

### Joint accounts

Staff can make an account joint: **Add joint holder** on the account's page, with the other customer's email
(the customer list can now be searched by exact email, `GET /api/customers?email=`, staff only). Up to three
holders besides the owner, who opened the account and stays its owner. Every holder sees the account in their
list (marked **Joint**) and can use it as the owner can: read it, send transfers from it, download statements,
use its pots and budgets, give it a name. Each person's daily transfer limit counts only what they sent
themselves, from any account; the ledger records who sent each customer transfer (`sent_by_customer_id`).
Staff see the holders by name and can take one off; the owner can't be taken off.

Some things stay with the owner: loans, credit cards, round-ups, scheduled payments and money requests are set
up only from the owner's own accounts, and transaction emails and alerts go to the owner. A customer who still
holds a joint account can't be deleted until they are taken off it. The API is `POST
/api/accounts/{id}/holders` (`{"customerId": ...}`) and `DELETE /api/accounts/{id}/holders/{customerId}`, staff
only; accounts carry `jointHolderIds`. Events `JOINT_HOLDER_ADDED` and `JOINT_HOLDER_REMOVED`. Migration V29.

### Savings pots

A savings account can have up to 10 **Pots**: named parts of its balance put aside for something, such as
"Holiday", each with an optional target and a bar towards it. Money in a pot never leaves the account, so it
still earns interest, but it can't be withdrawn or sent (by the customer, staff, scheduled payments or
anything else) until it is taken out of the pot again. The balance card shows what is available and what is
in pots. Removing a pot frees what was in it. Names are unique per account, ignoring case.

`accounts.set_aside` holds the total in an account's pots, next to its balance, so every withdrawal checks it
under the account's own optimistic lock; a database check keeps it within the balance. Moving money in or out
of a pot is not a ledger entry, as the balance does not change; the audit log has `POT_CREATED`,
`POT_MONEY_ADDED`, `POT_MONEY_TAKEN` and `POT_REMOVED`, naming them `pot-<id>` and keeping names out. The API
is `/api/accounts/{id}/pots` in `account-service`, for the account's owner and staff: `GET` lists, `POST`
makes one (`name`, `targetAmount`), `POST /{potId}/add` and `/{potId}/take` move an `amount`, `DELETE
/{potId}` removes. Each answers with all the pots and the balance split. Migration V27.

### Fixed deposits

An account's page has **Fixed deposits**: lock money away for 3, 6 or 12 months at a fixed rate. It leaves the
account at once (`FIXED_DEPOSIT_OUT`, category Savings, not spending for alerts) and comes back to the same account
when it matures, as `FIXED_DEPOSIT_IN` for the money and an `INTEREST` entry for what it earned, so year-end
statements and the interest report count it. Interest is the amount x rate / 365 for each day, dropping part-cents.
The rates are set in `.env` and a deposit keeps the ones it was opened with:

| Length | Setting | Default, a year |
| --- | --- | --- |
| 3 months | `FIXED_DEPOSIT_RATE_3_MONTHS` | 4.00% |
| 6 months | `FIXED_DEPOSIT_RATE_6_MONTHS` | 4.50% |
| 12 months | `FIXED_DEPOSIT_RATE_12_MONTHS` | 5.00% |
| Closed early, for the days held | `FIXED_DEPOSIT_EARLY_RATE` | 1.00% |

**Close early** shows what it would pay now against waiting. A deposit is between 100.00 and 100,000.00 from the
account's own free money, never its overdraft or pots, and an account can have 10 at once. A job checks every hour,
at 35 past, for ones that have matured; each is paid once. Opening and paying out send a transaction email. The
staff dashboard shows the total locked away. Table `fixed_deposits` (migration V33).

API, for whoever may use the account and for staff: `GET` and `POST /api/accounts/{id}/fixed-deposits`
(`{"amount", "months"}`), and `POST /api/accounts/{id}/fixed-deposits/{depositId}/close`.

### Recurring deposits

An account's page also has **Recurring deposits**: save the same amount every month for 6, 12 or 24 months at a
fixed rate. The first payment is taken when it is opened and the others on the same day of each month
(`RECURRING_DEPOSIT_OUT`, category Savings, not spending for alerts). At the end everything saved comes back to the
same account as `RECURRING_DEPOSIT_IN`, with an `INTEREST` entry for what it earned. Each payment earns interest for
the days it was held, worked out as for fixed deposits. The rates are set in `.env` and a deposit keeps the ones it
was opened with:

| Length | Setting | Default, a year |
| --- | --- | --- |
| 6 months | `RECURRING_DEPOSIT_RATE_6_MONTHS` | 4.50% |
| 12 months | `RECURRING_DEPOSIT_RATE_12_MONTHS` | 5.00% |
| 24 months | `RECURRING_DEPOSIT_RATE_24_MONTHS` | 5.50% |
| Closed early, for the days held | `RECURRING_DEPOSIT_EARLY_RATE` | 1.00% |

It saves between 100.00 and 25,000.00 a month from the account's own free money, never its overdraft or pots, and an
account can have 5 at once. A job runs every hour, at 30 past. A payment the account has too little money for is
tried every hour for 3 days (the customer is told once), then that month is missed: there is no charge, the deposit
carries on and simply pays out less. Opening, each payment, a payment that couldn't be taken and paying out send a
transaction email. The staff dashboard shows the total saved in them. Migration V41 adds `recurring_deposits` and
`recurring_deposit_payments`.

API, for whoever may use the account and for staff: `GET` and `POST /api/accounts/{id}/recurring-deposits`
(`{"monthlyAmount", "months"}`), and `POST /api/accounts/{id}/recurring-deposits/{depositId}/close`.

### Spending alerts

Any account can have one spending alert: an amount of money out per calendar month (in
`TRANSFER_LIMIT_TIMEZONE`) that the customer wants to hear about. Money out is what statements count:
withdrawals, transfers sent, loan repayments and card payments. The first time a payment takes the month
over the amount, the customer gets an email ("You have spent 1,250.40 this month from your account
ending 7265"), once per month at most. It is sent even when staff have turned transaction emails off,
because the customer asked for it. It never stops a payment. That is what the daily transfer limit and
card limits are for.

On the account's page, under **Money in and out**, **Set a spending alert** opens a form. The card then
shows this month's spending against the amount with a progress bar, which turns red once it is over.
Changing the amount starts afresh, so going over the new amount sends another email that month.
The account's owner and staff can set one; deleting the account removes it.

API: `GET /api/accounts/{id}/spending-alert` (204 when there is none), `PUT` with `{"amount"}`, and
`DELETE`. Events: `SPENDING_ALERT_SET`, `SPENDING_ALERT_REMOVED`, `SPENDING_ALERT_PASSED`.

### Scheduled payments

A customer (or staff, for them) can set up a monthly payment from one of their accounts to any account
number, on a day from 1 to 28, with an optional reference such as "Rent". It appears under **Scheduled
payments** on the customer's page, with the next date and how the last one went, and can be cancelled
there.

A job checks every hour (at 25 past) for payments due. Each is sent as the customer's own transfer, so it
counts towards their daily transfer limit (`CUSTOMER_DAILY_TRANSFER_LIMIT`) and is held to it; a payment
can't be set up for more than the limit. When it can't be sent (not enough money, over the limit, or the
account to pay is gone) it is tried every hour for three days (`bank.scheduled-payments.give-up-after-days`),
then that month is skipped. The customer gets one email per missed payment day, and the page shows why.
Payment days missed while the service was down are sent once when it starts again, not once per day missed.

A customer can have 10 active payments. An account with an active one can't be deleted until it is
cancelled. The API is `/api/scheduled-payments` in `account-service`: `GET` lists (`customerId=` for staff),
`POST` sets one up, `POST /{id}/cancel` cancels. The audit log names them `scheduled-<id>`.

### Regular payments

An account's page lists **Regular payments**: transfers it sends again and again to the same account, found
from its transfers out over the last 13 months. A payment counts when it went at least 3 times, about a week
(6 to 8 days) or about a month (25 to 35 days) apart each time, with every amount within 25% of the middle
one (bills change a little), and the last one is less than two gaps ago (otherwise it has probably
stopped). Several payments to one account on the same day count as one. Each shows the usual amount, when it
was last paid and when the next is expected. A monthly one that isn't scheduled yet has **Schedule it**,
which opens the monthly payment dialog filled in; one that is shows **Scheduled**.

Nothing is stored: the list is worked out each time from the ledger, so it needs no job and no migration.
The API is `GET /api/accounts/{id}/recurring` in `account-service`, for the account's owner and staff.

### Saved payees

A customer (or staff, for them) can save accounts they pay often under a name, such as "Landlord", under
**Saved payees** on the customer's page. The transfer form and the monthly payment dialog then offer a
**Payee** list that fills in the account number, and scheduled payments show the payee's name. The
account number must belong to an account when it is saved, which catches a mistyped number. Names are
unique per customer (ignoring case), as are account numbers; a customer can have 50.

Removing a payee doesn't change scheduled payments to that account. The API is `/api/payees` in
`account-service`: `GET` lists (`customerId=` for staff), `POST` saves (`customerId` in the body for staff),
`DELETE /{id}` removes. The audit log names them `payee-<id>` and keeps the names out.

### Pay by QR code

On their account's page a customer can **Get paid by QR**: a QR code, with an amount if they type one, holding a
link to this app (`https://<address>/#pay=<account number>&amount=<amount>`), and the same link to copy and
send. Anyone with an account at the bank who scans it with their phone's camera opens the app; after signing in
(the link waits through the sign-in page) they see **Pay by QR code** with the account to pay and the amount filled
in, pick the account to pay from and send it. It is an ordinary transfer: the daily limit, flags and everything
else apply as usual. The address is removed from the browser's address bar as soon as it is read. Staff are not
offered it.

The page builds the link from the address it was opened at, so the code works wherever the app is reached
(the Tailscale name, a real domain or localhost). The gateway draws it as an SVG at `GET /api/pay-qr?link=`
(signed-in people only, never forwarded to a service), with ZXing, and only for links of that exact shape, so
it can't be used to draw codes pointing elsewhere.

### Money requests

A customer can ask another customer for money with **Request money** under **Money requests**: the other
person's account number (or a saved payee), the amount, which of their own accounts it goes into, and an
optional note. The request goes to whoever owns that account. They see it on their page, with the
asker's name and the note, and get a notification (and an email, if transaction emails are on). They
can **Pay** it from any of their accounts, which is an ordinary transfer counting towards their daily
limit, or **Decline** it, which the asker is told about. The asker sees each request's status and can
cancel it while it is waiting. Unanswered requests expire after 30 days; answered ones stay in the lists
for 60 days.

Instead of an account number, the asker can type the other person's [payment name](#pay-by-name), such as
`ramu@bank`, here and when splitting a bill. The name is looked up when the request is sent, so it still reaches
the same person if they change the name later, and the asker's list shows the name they typed (`askedAddress`,
migration V43).

The asker never sees the other person's name, only the account number they typed (or their own payee
name for it), so typing account numbers can't be used to find out whose they are. Paying twice pays
once, and with too little money nothing is paid and the request keeps waiting. A customer can have 20
requests waiting at once. Staff can see a customer's requests but not act on them. The API is
`/api/money-requests` in `account-service`: `GET` lists both sides (`customerId=` for staff); `POST`
asks; `/{id}/pay`, `/{id}/decline` and `/{id}/cancel`. Events (`MONEY_REQUESTED` and so on) name them
`request-<id>` and keep the note out.

### Splitting a bill

**Split a bill** beside Request money shares a bill equally: the customer enters the total, the account
numbers of up to 10 people (saved payees are offered as they type), whether their own share is
included, and a note. Each person gets an ordinary money request for their share, which they pay or
decline as above; the dialog shows each share before sending. Shares are whole cents: with the asker
included, the asker's own share takes any odd cents; without, the first people named pay a cent more.
All the requests are made together or not at all (an unknown number, one of the asker's own accounts,
the same number twice, or going over the 20 waiting requests refuses the whole split). The requests
share a `split_id`, so "You asked" marks them "Split bill · 1 of 3 paid".

API: `POST /api/money-requests/split` with `{"toAccountId", "total", "includeMe", "accountNumbers",
"note"}` answers with the `splitId`, `yourShare` and the requests made. A `BILL_SPLIT` event goes to the
audit log; each request sends its own `MONEY_REQUESTED`.

### Help

Everyone has a **Help** button. Customers see answers to common questions and can ask the bank their
own; staff see every customer's questions (also from the **Help requests** tile), newest activity first,
and answer them. Either side can close a question, after which nobody can reply to it. Customers see
staff answers as from "the bank"; which member of staff wrote each one is still stored.

**Staff can write first.** **Send a message** on a customer's page starts a conversation in that customer's Help,
for example about a flagged payment.

**Nobody misses a reply.** When the bank writes, the customer gets a notification and an email, even with
transaction emails off. Neither says what was written, only to open Help: messages are only shown in the app.
Conversations with something unread are marked **New**, the customer's **Help** button shows how many, and the staff
**Help requests** tile shows how many have customer messages no member of staff has opened yet (opening one reads it
for all staff). Writing a message, or closing a conversation, counts as reading it.

The API is `/api/help-requests` in `customer-service`: `POST` asks (staff add `customerId` to write to that customer),
`GET` lists (a customer's own, or for staff everyone's, filtered with `status=WAITING_FOR_BANK`, `ANSWERED` or
`CLOSED`; each says whether it is `unread`), `GET /unread` counts, and `/{id}`, `/{id}/messages`, `/{id}/read` and
`/{id}/close` read, reply, mark read and close. Migration V10 adds who read what. A customer gets a 404 for anyone
else's question. Each customer may ask 5 open questions at a time (staff may write to anyone); subjects are up to 120 characters and
messages up to 2000. Deleting a customer deletes their questions. Events and the audit log record only
ids (`HELP_REQUEST_OPENED`, `HELP_MESSAGE_SENT`, `HELP_REQUEST_CLOSED`, with the question as `help-<id>`),
never what was written.

### Children's accounts

A child is a customer like any other, with their own sign-in and accounts. On the child's page, staff link them to a
parent or guardian (**Family**, then the parent's customer number). The parent then sees **Your children** on their
own page:

- **See, not move.** The child's own accounts with their balances, and the latest entries of each. The parent can't
  open the child's accounts or move their money; only the child can.
- **Pocket money.** Every week on a chosen day, from one of the parent's accounts (joint ones too) into one of the
  child's, up to `bank.children.max-pocket-money` (500.00). A job checks every hour, at 20 minutes past. If the
  parent's account hasn't enough that day, nothing is paid that week and the parent is told, always (also by email);
  weeks missed while the service was down are paid once, not once each.
- **A lower daily limit.** The parent can set the most the child can send by transfer in a day, below the bank's (or
  staff's) limit. The child can't remove it or set their own above it. Staff can still raise it for one day.

Children can't have credit cards, loans or overdrafts: staff can't link a customer who has one, and none can be
given to a child. A child has one parent here, can't be a parent, and a parent can't be someone's child. A customer
linked either way can't be deleted until staff **Unlink** them, which stops pocket money and removes the parent's
limit.

The child is always told when they are linked or unlinked; pocket money received is a normal message, like a
transfer. The API is `/api/children` in `account-service`: `GET` (a customer's own family; staff add `customerId=`),
`POST` and `DELETE /{childId}` (staff), `GET /{childId}/accounts/{accountId}/transactions` (the parent or staff), and
`PUT`/`DELETE /{childId}/pocket-money` and `/{childId}/limit` (the parent). Migration V36 adds the `children` table
and `customer_transfer_limits.parent_limit`. Events: `CHILD_LINKED`, `CHILD_UNLINKED`, `POCKET_MONEY_SET`,
`POCKET_MONEY_STOPPED`, `POCKET_MONEY_PAID`, `POCKET_MONEY_MISSED`, and `TRANSFER_LIMIT_CHANGED` with
`PARENT_LIMIT` or `PARENT_LIMIT_REMOVED`. **Download my data** includes a parent's pocket money settings and the
parent's limit.

### Interest certificate

For an income tax return, a customer downloads an **interest certificate** for an Indian financial year
(1 April to 31 March) from their page: pick the year (last year's is chosen, since that is the one a return
needs) and **Download**. The PDF lists each account the customer owns with the savings interest paid into it and
the interest of fixed and recurring deposits paid out in that year, in the account's currency, and the total in rupees (each
payment at its value in rupees when it was paid). It says that no tax was deducted at source, since the bank
deducts none. The current year is marked "so far".

`GET /api/accounts/interest-certificate?year=2025` in `account-service` gives 2025-26 (a customer gets their own;
staff add `customerId=`). No migration.

### Card spending controls

On a card's page, **Spending controls** let the customer (or staff) turn **online purchases**, **purchases abroad**
and **contactless payments** on or off, and set the **most it can spend in a calendar month**. A card allows
everything until something is turned off; chip and PIN at home is never stopped by these (freezing the card
still stops everything). The page shows what the card has spent this month.

A purchase the controls stop is refused (`422`, with `refusedByControls`), nothing is charged, and the customer
always gets a notification and an email saying what was refused and why, so an attempt by someone else doesn't go
unnoticed. That notice is kept even when the request carried an Idempotency-Key.

Purchases (`POST /api/cards/{id}/purchases`, recorded by staff in place of a shop) now say how they were made:
`channel` is `IN_STORE` (the default), `CONTACTLESS` or `ONLINE`, and `international` is true for one made abroad.
The controls are `GET`/`PUT /api/cards/{id}/controls` (`online`, `international`, `contactless`, `monthlyCap`, null
for none). Migration V40 adds `card_controls`; events `CARD_CONTROLS_CHANGED` and `CARD_PURCHASE_BLOCKED`.

### Pay by name

A customer can pick a **payment name**, shown as `name@bank` (for example `ramu.k@bank`), that others pay instead
of typing a 12-digit account number. It is set on their own page (**Pick a payment name**) with the account it
pays into, one of their own, and can be changed or removed at any time; a changed or removed name is free for
anyone. Names are 3 to 20 letters, digits and dots, start with a letter, ignore case, and can't be one the bank
might seem to use (`bank`, `support`, `security` and the like). Each customer has at most one, and it goes when
its account is closed.

To pay one, type the name in a transfer's **To** box. The app looks it up and asks to confirm, showing the
owner's first name and the first letter of their last name (`Ramu K.`), so the payer can check it is the right
person without being given a full name; the money then goes to that account as a normal transfer, with the
usual limits and checks. Staff see a customer's name on their page and can remove a misleading one.

The API is `/api/payment-address` in `account-service`: `GET` (a customer's own; staff add `customerId=`),
`PUT` (customers: `handle`, `accountId`), `DELETE` (the customer, or staff with `customerId=`) and
`GET /lookup?address=` (anyone signed in). Migration V39 adds the `payment_addresses` table; events
`PAYMENT_ADDRESS_SET` and `PAYMENT_ADDRESS_REMOVED`. **Download my data** includes it.

### Bill payments

Customers pay electricity, phone and other bills with **Pay a bill** under **Bills** on their page: who to pay, the
number on the bill, the amount and one of the rupee accounts they hold. The last 20 are listed, with **Pay again**
to fill in the same biller and number. Staff keep the list of companies under **Billers** on the start page: add
one, change it, or turn it off (past payments keep it, so billers are never deleted). The **Bills** section appears
once there is a biller. Billers are only names in this system: the money leaves the account, as with a cash
withdrawal, and nothing is sent to a real company.

A payment is a `BILL_PAYMENT` entry that names the biller on statements, in category Bills. It counts towards
spending alerts and **the daily transfer limit**, which transfers and bills share, and is rounded up like other
payments. The emailed code and the limit for new payees don't apply, since only staff decide who is on the list.
It sends a transaction email. The number on the bill stays out of events and the audit log.

API: `GET /api/billers` (customers get the active ones), `POST` and `PUT /api/billers/{id}` (staff), `GET
/api/bill-payments` (a customer's own; staff add `customerId=`) and `POST /api/bill-payments` (customers:
`accountId`, `billerId`, `reference`, `amount`). Migration V44 adds `billers`, `bill_payments` and
`account_transactions.biller_name`.

### Second approval

Some staff actions happen only once a **second member of staff**, a manager, approves them, so one person can't move large
amounts or raise limits alone:

- deposits, withdrawals and staff transfers of `APPROVAL_AMOUNT` (50,000.00) or more, counted in rupees for
  accounts in other currencies;
- any increase of an overdraft limit;
- any raise of a customer's daily transfer limit, lasting or for today (also **Back to the bank's limit** when that
  is higher);
- credit card limits of `APPROVAL_CARD_LIMIT` (10,000.00) or more, on a new card or a raised limit.

Lowering things, and anything smaller, happens at once. The action answers `202` with the request instead of
the result, and the app says it was sent for approval. Staff see waiting requests under **Approvals**
(`GET /api/approvals` in `account-service`) and **Approve** or **Turn down** them (`POST /{id}/approve`,
`POST /{id}/reject`); nobody can approve their own request, only take it back. On approval it is carried out by
the same code as always, checked again then: if it can't be done (for example the money for a withdrawal isn't
there), nothing changes and it keeps waiting. Requests lapse after 24 hours. `APPROVALS_ENABLED=false` turns it
off. Migration V38 adds the `approvals` table; events `APPROVAL_REQUESTED`, `APPROVAL_APPROVED`,
`APPROVAL_REJECTED` and `APPROVAL_CANCELLED` go in the audit log, and the action itself is recorded as done by
whoever approved it.

**Adding staff.** Under **Staff** (`/api/auth/staff` in `auth-service`), a manager adds a colleague with a role,
their email and a first password to share securely. While there is only one manager, they add people alone,
so that there can be someone to approve their requests. After that, a new member of staff can't sign in
until another manager approves them; whoever added them can take it back. Every member of
staff is emailed about each addition and approval, and each is in the audit log (`STAFF_ADDED`,
`STAFF_ADDED_PENDING`, `STAFF_APPROVED`, `STAFF_REJECTED`). Auth migration V10 adds `users.pending`,
`added_by_user_id` and `approved_by_user_id`.

### Staff roles

Each member of staff has a role, shown next to their email:

| Role | May |
|---|---|
| **Manager** | do everything |
| **Teller** | do the daily work: customers and their sign-ins, accounts, deposits, withdrawals, transfers, freezing cards, notes and help. Not the decisions below |
| **Auditor** | see everything staff can see, and change nothing but their own password and two-step sign-in |

Only managers decide on loans, issue cards and change card, overdraft and daily transfer limits; decide on disputes and
flagged payments; approve or turn down colleagues' requests; set exchange rates and billers; reactivate dormant accounts;
delete customers and accounts; and add, approve and change staff. The page hides what someone may not do, and the
services refuse it with a 403.

Everyone who was on the staff before roles existed is a manager, as is the first staff login. A manager changes a
colleague's role with **Change role** under **Staff**, never their own, and two managers must be left. The
colleague is signed out everywhere, so the new role counts at once, and all staff are emailed (event
`STAFF_ROLE_CHANGED`). Staff who were signed in while this was installed can only read until they sign in again.

The gateway keeps the role in the session and puts it in the internal token (`staffRole`); `ServiceSecurity` refuses
every change by an auditor before a service's own rules, and `hasAuthority(ServiceSecurity.MANAGER)` marks what is
for managers. API: `PUT /api/auth/staff/{id}/role` (`{"role": "MANAGER" | "TELLER" | "AUDITOR"}`). Auth migration V12
adds `users.staff_role`.

### Foreign currency accounts

The bank's own currency is INR: every amount from before this, and every account opened without saying otherwise,
is in rupees. Staff can also open checking or savings accounts in **USD, EUR, GBP or AED** (**New account**,
then the currency), once that currency has a rate. Every amount of an account is in its currency, and the app,
emails, statements, CSV exports and receipts show the code next to amounts that are not in rupees.

**Rates are set by staff.** The **Exchange rates** tile shows how many rupees one unit of each currency is worth;
staff change it there (`PUT /api/exchange-rates/{currency}`), and a new rate applies from then on. There is no
outside rate service. A rate can't be removed, so every foreign account always has one.

**Converting.** Money sent between accounts in different currencies arrives converted at the staff rate less the
bank's margin (`CURRENCY_MARGIN_PERCENT`, 1.00%), rounded down to the cent. Before sending, the app asks
`GET /api/exchange-rates/quote` and shows what will arrive and the rate, margin included, for the customer to
confirm. The arriving entry keeps what was sent, its currency and the rate (`originalAmount`, `originalCurrency`,
`exchangeRate`).

**Limits stay in rupees.** The daily transfer limit, the new-payee limit, the amount that needs an emailed code and
unusual-payment checks all count an amount at its value in rupees (the staff rate, no margin). Each entry stores
that value (`account_transactions.amount_inr`, filled in by the database when it is written), so totals across
accounts (limits, the staff dashboard, the interest report, monthly summary totals) add up correctly; the dashboard
counts foreign balances at today's rates.

Only rupee accounts can have loans, credit card payments or cashback, overdrafts, fixed or recurring deposits, round-ups,
scheduled payments, money requests or pocket money. Migration V37 adds `accounts.currency`, the `exchange_rates`
table, and the rupee value and conversion details on each entry.

### Download my data

A customer can download everything the bank holds about them: **Download my data** at the top of the page gives a
ZIP with a `README.txt` and one JSON file per kind of thing (profile, Help conversations and messages,
notifications, sign-in details and known browsers, accounts including joint ones, transactions, categories, goals,
pots, round-ups, auto-sweep, budgets, fixed and recurring deposits, cards and their statements and cashback, loans and repayments, payees,
scheduled payments, bill payments, money requests, disputes, flagged payments and the daily transfer limit). Times are in UTC.

Left out on purpose: the password hash, sign-in and transfer codes, which member of staff did what, staff's notes
about the customer, why a payment was flagged, and other people's details (the other holder of a joint account, the
other side of a money request). Each service lists the columns it hands out, so a column added later is never
included by accident.

The gateway's `GET /api/my-data` (customers only) asks account-service (`GET /api/my-data`), auth-service
(`GET /api/auth/my-data`) and, last, customer-service (`GET /api/my-data`) with a token for that customer, so each
can only hand out that customer's data. customer-service then records `PERSONAL_DATA_DOWNLOADED`, and the customer
gets a notification and an email, even with transaction emails off, so a download by someone else signed in as them
does not go unnoticed. If any part can't be gathered, nothing is downloaded and the customer is not told. No
migration.

### Availability

A service being down now only affects what needs it. Accounts can still be read if `customer-service`
is down, but opening one fails with a 503. If `auth-service` is down nobody can sign in, and customer
updates and deletes fail, but existing sessions can still read.

The gateway keeps sessions in Redis, so restarting or redeploying it signs nobody out, and more than
one copy could run behind a load balancer. Redis saves to disk, so restarting it doesn't sign anyone
out either. While Redis is down, signing in and anything needing a session answers with a 503 (the
start page still loads), and the gateway reports itself unhealthy, which raises `ServiceUnhealthy`.
Sessions end after 30 minutes unused. If a gateway upgrade changes what a session holds, sessions it
can't read count as signed out.

### Status page

Anyone can open **`/status.html`** (no sign-in; the sign-in page links to it) to see whether the bank is working:
the website, signing in, accounts and payments, customer details, help and emails, and staying signed in (Redis),
each **Working** or **Not working** now, its uptime over 30 days, and a bar per day (UTC) for the last 30 days
coloured by how much of the day it worked (each bar also says it in words). It refreshes every minute and only
ever says up or down.

The gateway checks each service's `/actuator/health` and Redis once a minute (`bank.status.check-every`), keeps
the latest result in memory, and counts checks and passes per part per day in Redis (`bank:status:<day>`, kept
35 days). The website counts as up for each minute the gateway was running to check, so time it was down shows as
missing minutes. While Redis is down nothing is recorded, and that part shows as not working. The data is
`GET /status.json`, public; the page fetches it without cookies, so it works even when sessions don't. For
alerts and detail, Prometheus and Grafana still have the full picture.

### Sign-in limits

Each email gets 5 sign-in attempts in a 15-minute window. After that the answer is a 429 and no password
is checked, even a correct one, until the window ends. Signing in successfully or staff setting a new
password clears the count. Emails with no account are limited the same way, so the limit doesn't reveal
who has one, and only a hash of the email is stored.

Each browser address also gets 20 failed sign-ins in 15 minutes, over all emails, so one source trying
a few guesses against many emails is stopped too. Only failures count: many people signing in from one
office are not limited, and a correct password does not wipe out earlier failures. An attempt refused
for its address is not counted against the email. Set `SIGN_IN_MAX_FAILURES_PER_ADDRESS` in `.env` to
change the 20. Only a hash of the address is stored.

Limits on both still have gaps. Someone who knows an email can keep that person out for 15 minutes at
a time, and anyone sharing an address with an attacker is stopped with them. `ManyFailedSignIns` still
catches both. The gateway uses the address the connection comes from:

- Here, Docker may show every browser as coming from one address on its own network, so the address
  limit can apply to all browsers together.
- Behind a proxy or load balancer in production, every browser comes from the proxy. Set
  `GATEWAY_FORWARD_HEADERS=native` so the gateway reads `X-Forwarded-For` instead, but only when that
  proxy is the only way in, because anyone reaching the gateway directly could send that header and
  pick their own address.

## Events and monitoring

```
docker compose --profile monitoring up -d --build
```

| Tool | Address | Sign-in | What it's for |
|---|---|---|---|
| Grafana | http://localhost:3000 | `admin` / `admin` | The **Bank health** dashboard: is each service up, traffic, errors, response times |
| Kibana | http://localhost:5601 | `elastic` / `elastic_dev_password` | Searching logs, events and heartbeats (open **Discover**) |
| Prometheus | http://localhost:9090 | none | Raw metrics and **Alerts** |
| Alertmanager | http://localhost:9093 | none | Which alerts are being sent, and silencing them |
| Elasticsearch | https://localhost:9200 (the browser warns about the certificate) | `elastic` / `elastic_dev_password` | Stores what Kibana searches |
| Tempo | through Grafana | | Stores traces: one request followed through every service it touched |

The monitoring tools add about 4 GB of memory, and the logs take some minutes to appear after the first
start. Without the profile, the bank and Kafka run alone. To use your own Grafana password, set
`GRAFANA_ADMIN_PASSWORD` before its first start.

Kafka and Elasticsearch ask everyone to sign in, each with a login of its own that can do only its job:

| Login | Signs in to | Used by | May |
|---|---|---|---|
| `bank` | Kafka | the four apps | send events and heartbeats; read events (for emails) |
| `filebeat` | Kafka | Filebeat | send log lines |
| `logstash` | Kafka | Logstash | read logs, events and heartbeats |
| `admin` | Kafka | the brokers, among themselves, and their health check | anything |
| `elastic` | Elasticsearch, Kibana | you, and the setup scripts | anything |
| `kibana_system` | Elasticsearch | Kibana | what Kibana needs |
| `logstash_bank` | Elasticsearch | Logstash | create and write only the `bank-*` indices |
| `grafana_bank` | Elasticsearch | Grafana's "Bank logs" | read only the logs |

Their passwords have local defaults; set your own in `.env` (see `.env.example`), then run
`docker compose --profile monitoring up -d`. The Elasticsearch passwords must not contain `"` or `\`.
Both enforce the "May" column. For Kafka, `kafka-setup` writes the rules (`kafka/setup.sh`) on
every start, and Kafka refuses anything they do not allow: Filebeat cannot read bank events, Logstash
cannot write anything, and the apps cannot read the logs. The four apps share the `bank` login, so
each of them may also read events, which only customer-service does (for transaction emails).

**Traces** show where a request's time went. In Grafana, open **Explore**, choose **Traces**, and search,
for example for slow requests (`{duration > 500ms}`) or failed ones (`{status = error}`). A trace shows
the gateway, each service it called and how long each took. **Logs for this span** opens that request's
log lines; in Kibana, search for `traceId:"<id>"`. Every request is traced and kept for 3 days; set
`TRACING_SAMPLING_PROBABILITY` (for example `0.1`) to trace fewer. Health checks, metric scrapes and
background jobs are not traced. Without the monitoring profile, traces are dropped.

An event stays in the trace of the request that caused it. The outbox sends it a moment later, in the
background, so it keeps the request's `traceparent` and sends it as a Kafka header: the trace shows a
`bank.events send` step, then customer-service reading the event (for example to send an email).
Events from background jobs, such as savings interest, have no request and are sent without a trace.

**Kafka topics**

| Topic | Contains | Written by |
|---|---|---|
| `bank.events` | What happened, such as `MONEY_DEPOSITED` or `CUSTOMER_CREATED` | Each service's outbox |
| `bank.health` | A heartbeat from every service every 30 seconds | Each service |
| `bank.logs` | Every service's log lines | Filebeat |

Logstash copies all three into Elasticsearch, which keeps 14 days. Kafka keeps 7 days. `kafka-setup`
makes the topics, each with one partition, so events stay in the order they were sent.

**Kafka runs as three brokers** (`kafka-1`, `kafka-2`, `kafka-3`), and each topic has a copy on all
three. Kafka counts a write once two copies have it, so it keeps working, and loses nothing it
confirmed, while any one broker is down. With two down it refuses writes until one is back; the
services' events then wait, as below. The three take about 1.9 GB of memory together.

**Events can't get out of step with the data.** A service writes an event to its own `outbox_events`
table in the same transaction as the change, and a background job then sends it to Kafka. So if Kafka is
down, banking carries on and events wait: nothing is lost, and the **Events waiting for Kafka** panel
shows the queue. An event can be delivered twice after a crash, so anything consuming the topic should
ignore a repeated `eventId`, as the Logstash pipeline does.

**Events hold ids and amounts, never names, emails or passwords.** Keep it that way when adding one,
because they get copied to Kafka and Elasticsearch.

**Alerts** show in Prometheus and on the dashboard, and Alertmanager can email them. To turn that on:

1. Copy `.env.example` to `.env` and fill it in. `.env` stays out of Git.
2. Run `docker compose --profile monitoring up -d alertmanager`.
3. Send yourself a test:
   ```
   docker compose exec alertmanager amtool alert add TestAlert severity=info --annotation=summary="Test alert from the bank" --alertmanager.url=http://localhost:9093
   ```
   It should arrive within about a minute. If not, `docker compose logs alertmanager` says why.

The alerts are `ServiceDown`, `ServiceUnhealthy`, `KafkaBrokerDown`, `KafkaDown`, `HighErrorRate`, `EventsNotReachingKafka`,
`BackupFailed`, `BackupTooOld`
and `ManyFailedSignIns`. `KafkaBrokerDown` means one broker can't be reached: Kafka still works, but
bring it back. `KafkaDown` means fewer than two can, so Kafka takes no events. Both only check that the
brokers accept connections, so one that accepts them but has stopped working shows up later, as
`EventsNotReachingKafka`.

You get one email per problem and service, a reminder every 4 hours while it lasts, and another when it
has gone away. Going on holiday or doing maintenance? Silence alerts at http://localhost:9093.

## Database logins

Each service's database has two logins of its own, and neither can connect to any other database:

| Login | Used by | May |
|---|---|---|
| `customer_owner`, `account_owner`, `auth_owner` | the `*-migrate` steps only | own the database and change its tables |
| `customer_service`, `account_service`, `auth_service` | the running service | read and write rows; add to and read the audit log |

The services never get the owner passwords, so one that is broken into cannot change or drop its
tables, empty them with `TRUNCATE`, or remove the trigger that protects the audit log. It cannot change
or delete audit log rows either way. The main user (`DB_USERNAME`, `bank` by default) is used only by
`db-init` and the backups.

On every `up`, `db-init` creates the logins, sets their passwords from `.env` and hands each owner
anything in its database that someone else owns. Then each `*-migrate` step runs that service's
migrations with Flyway (the same version the services' tests use), and grants the service's login its
rights again (`db-init/after-migrate/afterMigrate.sql`). Only then do the services start. So `up`
brings an older database up to date by itself. To change a password, set it in `.env` and run
`docker compose up -d`. Restoring a backup runs `db-init` and the migration steps again before the
services start.

The services still run their migrations themselves in tests, where there is only one login.

## Backups

The `backup` container backs up every database once a day, into the `backups` folder next to this file
(not a Docker volume, so `docker compose down -v` cannot remove them). Each backup is then restored into
a scratch database to prove it works, and only backups that pass count. The newest 7 are kept.

It backs up at `BACKUP_TIME` (02:00 UTC by default), or as soon after as the computer is on. If the
newest good backup is more than a day old, it backs up straight away. Change the settings in `.env`;
see `.env.example`. A folder on another disk (`BACKUP_DIR`) protects against losing this one.

```
docker compose exec backup sh /backup.sh list      # the backups, and whether each passed its test
docker compose exec backup sh /backup.sh now       # take one now, for example before an upgrade
sh scripts/restore-backup.sh 2026-11-06_020000     # put one back
```

Restoring stops the services, loads every database from the backup under a temporary name, and only
swaps them in when all of them loaded. If it fails, nothing has changed. The databases it replaced are
kept as `<name>_before_restore` until the next restore, so you can still copy something out of them.
Restore all the databases together: they refer to each other's ids. Events sent to Kafka after the
backup was taken are not undone.

The alerts `BackupFailed` and `BackupTooOld` (no good backup for 30 hours) tell you when backups stop
working.

### Copies off this computer

The `backups` folder is on the same disk as everything else, so a dead disk or a lost laptop would take
the backups with it. With `BACKUP_OFFSITE_DIR` (for example a folder inside OneDrive, which uploads it)
and `BACKUP_ENCRYPTION_PASSWORD` set in `.env`, every verified backup is also packed into one file,
encrypted with AES-256 (GnuPG), and written there as `bank-backup-<name>.tar.gpg`. The copy is then
decrypted again and every dump checked against its checksum; only a copy that reads back counts. The
newest `BACKUP_OFFSITE_KEEP` (30) are kept. Nothing is ever written there unencrypted, and the password
is passed to GnuPG on standard input, never on a command line.

**Keep the password somewhere other than this computer too**, such as a password manager: if the
computer is lost, the copies can't be opened without it. A failed copy doesn't fail the backup itself;
the alert `BackupOffsiteCopyTooOld` fires when no copy has worked for 36 hours.

```
docker compose exec backup sh /backup.sh offsite           # copy the newest backup off this computer now
docker compose exec backup sh /backup.sh offsite-list      # the copies kept there
docker compose exec backup sh /backup.sh fetch bank-backup-2026-11-18_020000.tar.gpg   # bring one back
```

To recover on a new computer: set up the project and `.env` (with the same `BACKUP_ENCRYPTION_PASSWORD`
and `BACKUP_OFFSITE_DIR` pointing at the synced folder), start the stack, `fetch` the newest copy, then
`verify` it and put it back with `scripts/restore-backup.sh`.

### Restore drill

Every 30 days (`BACKUP_DRILL_DAYS`), once that day's backup has its copy off this computer, the backup
service does what recovering on a new computer would: it opens the newest encrypted copy in
`BACKUP_OFFSITE_DIR` with `BACKUP_ENCRYPTION_PASSWORD`, checks every dump against its checksum,
restores each database into a scratch database (`bank_drill_check`) and checks that all its tables came
back with rows in them. Nothing is kept and the bank is not touched. A failed drill is tried again the
next day. The first one runs on the first day after it is turned on.

The alert `BackupRestoreDrillFailed` fires when the latest drill failed (a damaged copy, a changed
password, a dump that won't restore), and `BackupRestoreDrillTooOld` when none has passed for 35 days.
The metrics are `bank_backup_drill_last_run_success` and `bank_backup_drill_last_success_timestamp_seconds`.
To run one now:

```
docker compose exec backup sh /backup.sh drill             # the newest copy
docker compose exec backup sh /backup.sh drill bank-backup-2026-11-18_020000.tar.gpg   # a given one
```

Alerts only fire while the stack is running: if Docker or the computer is off, nothing is backed up and
nothing tells you. When the stack starts again, a backup is taken straight away if the newest is over a
day old.

## Real domain

The bank can be reached on a domain you own, such as `https://bank.example.com`, through a
[Cloudflare Tunnel](https://developers.cloudflare.com/cloudflare-one/networks/connectors/cloudflare-tunnel/).
The `cloudflared` container makes an outgoing connection to Cloudflare, so nothing is opened on the
router, the home IP address stays hidden, and Cloudflare provides the public HTTPS certificate.
[Cloudflare Access](https://developers.cloudflare.com/cloudflare-one/access-controls/) sits in front:
only the email addresses you list can reach even the sign-in page. Everything else stays on
`localhost` as before. The site is only up while this computer and Docker are.

The domain must use Cloudflare for its DNS. In the [Cloudflare dashboard](https://dash.cloudflare.com):

1. **Zero Trust → Networks → Connectors → Create a tunnel**, type **Cloudflared**, name it `bank`.
   On the install page, pick **Docker** and copy the token (the long text after `--token`).
2. In the tunnel's **Published application routes** (called **Public hostnames** in older versions of
   the dashboard), add a route: subdomain `bank`, your domain, service **HTTPS**, URL `gateway:8443`.
   Under **Additional application settings → TLS**, set **CA Pool** to `/certs/ca/ca.crt`. That way
   the tunnel checks the gateway's certificate against the stack's own authority. Leave **No TLS
   Verify** off.
3. **Zero Trust → Access controls → Applications → Add an application → Self-hosted**. Add
   `bank.<your domain>` as its public hostname and give it a policy: action **Allow**, include
   **Emails** with your address. Choose **One-time PIN** as the login method. A session of 24 hours
   is a reasonable length.
4. Add these to `.env`. The token is a password for the tunnel, so keep it out of Git and
   chat messages:

   ```
   CLOUDFLARE_TUNNEL_TOKEN=<the token from step 1>
   APP_BASE_URL=https://bank.<your domain>
   GATEWAY_FORWARD_HEADERS=native
   ```

   `APP_BASE_URL` makes password-reset links point at the real address, and turns on HSTS for that
   name only (localhost never gets it, so Grafana and Kibana stay reachable over plain HTTP).
   `GATEWAY_FORWARD_HEADERS=native` makes the gateway read the browser's address from the tunnel's
   `X-Forwarded-For`, so failed sign-ins are limited per visitor rather than for everyone at once.
   That is safe here because the tunnel is the only way in from outside: the gateway's own ports are
   published on this computer only (`127.0.0.1`).
5. Start it, adding `--profile public` to the usual command:
   `docker compose --profile monitoring --profile public up -d --no-build`. Give the gateway a
   moment, then `docker compose ps cloudflared` shows `healthy`, and the tunnel shows **Healthy** in
   the dashboard.

Without `--profile public` the tunnel does not run and the bank is on `localhost` only, even with the
token in `.env`. To take the bank off the internet: `docker compose stop cloudflared`.

## On your own devices, without a domain (Tailscale)

[Tailscale](https://tailscale.com) joins this computer and your phone or laptop into a private network
(a "tailnet"). The bank gets an address like `https://my-pc.tail1234.ts.net`, with a real certificate,
that only devices signed in to your Tailscale account can open. Nothing is public, no domain is
needed, and it is free for personal use. Like the tunnel, it only works while this computer and
Docker are on. Use this or "Real domain" above, not both.

1. Install Tailscale on this computer (https://tailscale.com/download) and on each device you want
   to use, and sign in to all of them with the same account.
2. At https://login.tailscale.com/admin/dns, check **MagicDNS** is on and click **Enable HTTPS**.
3. Pass the address on to the gateway, for your tailnet only:

   ```
   & "C:\Program Files\Tailscale\tailscale.exe" serve --bg https+insecure://localhost:8443
   ```

   It prints the address, ending in `.ts.net`, and says **tailnet only**. `https+insecure` is fine
   here: it only skips checking the gateway's own certificate on this computer, while browsers get
   Tailscale's real one. Do not use `tailscale funnel`, which would put the bank on the internet.
4. Add to `.env`, with your address, then apply it with
   `docker compose --profile monitoring up -d --no-build` (the gateway and auth service restart):

   ```
   APP_BASE_URL=https://my-pc.tail1234.ts.net
   GATEWAY_FORWARD_HEADERS=native
   ```

   As with the tunnel, password-reset links then use that address and it gets HSTS; `localhost` does
   not. The gateway's ports stay on this computer only, so reading `X-Forwarded-For` is safe.

The setting survives restarts: Tailscale starts with Windows and remembers it.
`tailscale serve status` shows it, and `tailscale serve --https=443 off` stops it.

## Before production

This is set up for local development. Before real use:

- Set your own `DB_PASSWORD`, the six `*_DB_PASSWORD` and `*_DB_OWNER_PASSWORD` values,
  `REDIS_PASSWORD` and `GRAFANA_ADMIN_PASSWORD`. For a real domain, see "Real domain" above:
  Cloudflare supplies the public certificate, and HSTS comes on with `APP_BASE_URL`.
- Set your own passwords for Kafka and Elasticsearch (the `KAFKA_*_PASSWORD`, `ELASTIC_PASSWORD` and
  other values in `.env.example`). Kafka's three brokers run on one computer here; on real servers,
  put each on its own machine, or one machine failing still takes all three down.

## Tests

`.\gradlew.bat build` runs everything and needs Docker.

- Each service's tests use real PostgreSQL, with the other services stubbed.
- `gateway` tests check forwarding and what is stripped, against a stub service.
- `e2e-tests` starts all four packaged jars and drives them through the gateway, as a browser would.
