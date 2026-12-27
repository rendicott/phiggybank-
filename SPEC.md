# Phiggy Bank — Product & API Specification (v1)

A savings-tracker for kids. Each **child account** mirrors a real-world piggy bank with a
running balance of *fake* funds. **Adult accounts** are management-only (no balance): they
link to one or more children, can see child balances, and can deposit funds into child
accounts. Every deposit/withdrawal on a child account notifies the linked adults.

## Accounts model
- Login = username + password. **No email, no recovery flow.**
- Passwords stored as salted hashes in DynamoDB: `pbkdf2_sha256$<iterations>$<salt_b64>$<hash_b64>`
  (PBKDF2-HMAC-SHA256, 600,000 iterations, 16-byte random salt — stdlib only, no native deps).
- At creation, checkbox: child or adult.
  - **child**: must select ≥1 existing adult accounts to link to. Has a balance (starts 0).
  - **adult**: optional phone number (E.164) for SMS alerts. No balance.
- Auth sessions: opaque bearer token (32 random bytes, hex). Server stores only SHA-256 of
  the token in the sessions table with a TTL (30 days). `Authorization: Bearer <token>`.

## API (base https://phiggybank.bytester.net, stage $default, JSON)
All error responses: `{"error": "<code>", "message": "<human readable>"}` (4xx/5xx).

| Method | Path | Auth | Body / Notes |
|---|---|---|---|
| POST | /api/v1/auth/register | – | `{username, password, fullName, accountType:"child"\|"adult", phoneNumber?, linkedAdults?:[username]}` → 201 `{token, account}`. Username unique (case-insensitive, stored lowercase, 3–32 chars [a-z0-9._-]). Child requires ≥1 existing adult in linkedAdults; adult must not send linkedAdults. |
| POST | /api/v1/auth/login | – | `{username, password}` → `{token, account}` |
| POST | /api/v1/auth/logout | ✓ | invalidates current session |
| GET | /api/v1/me | ✓ | child: `{account, balance, recentTransactions:[tx], unreadNotifications:n}` adult: `{account, children:[{username, fullName, balance}], unreadNotifications:n}` |
| PUT | /api/v1/me/links | ✓ child | `{adults:[username]}` replace linked adults (each must exist & be adult) |
| POST | /api/v1/transactions | ✓ child | `{type:"deposit"\|"withdrawal", amount}` amount>0, max 2 decimals. Withdrawal cannot make balance negative (409 `insufficient_funds`). Creates tx on own account; notifies all linked adults. |
| GET | /api/v1/transactions | ✓ child | `?limit=50` → `{transactions:[tx]}` newest first |
| GET | /api/v1/children | ✓ adult | linked children → `{children:[{username, fullName, balance, lastActivity}]}` |
| POST | /api/v1/children/{childUsername}/deposit | ✓ adult | `{amount}` — only for linked children. Creates deposit tx on child account; notifies linked adults (incl. actor) and the child. |
| GET | /api/v1/notifications | ✓ | `{notifications:[{id, type, message, createdAt, read}]}` newest first |
| POST | /api/v1/notifications/read-all | ✓ | marks all read |

`tx` = `{id, account, type:"deposit"|"withdrawal", amount, source:"child"|"adult", byUsername, createdAt(ISO8601)}`
`account` = `{username, fullName, accountType, phoneNumber?, balance? (child only), linkedAdults?, linkedChildren?}`

Amounts: store as integer **cents** in DynamoDB (`amountCents`); API accepts/returns decimal
strings or floats with ≤2 decimals. Balance kept in users table (`balanceCents`).

## Notifications
- In-app feed: rows in notifications table for each recipient.
- SMS: SNS topic `phiggy-adult-alerts`, one SMS subscription per adult phone; publish on
  every transaction affecting a linked adult. (SMS delivery in us-east-2 may require an AWS
  support ticket for a sender ID — infra must not fail if subscription confirm is pending.)

## DynamoDB tables (PayPerRequest, on-demand)
- `phiggy-users`: PK `username` (lowercase). Attrs: fullName, accountType, passwordHash,
  phoneNumber, balanceCents, linkedAdults (list), linkedChildren (list), createdAt.
  GSI `by-lower-username` not needed — PK is already lowercase-normalized.
- `phiggy-transactions`: PK `account` (username), SK `createdAtISO`. Attrs: id, type,
  amountCents, source, byUsername.
- `phiggy-sessions`: PK `tokenHash`, TTL attr `expiresAt`.
- `phiggy-notifications`: PK `recipient`, SK `createdAtISO`. Attrs: id, type, message, read, txId.

## Infra (Terraform, AWS account 514723210267, region us-east-2)
- Lambda **Python 3.13**, one function `phiggybank-api` (handler routes the table above),
  256 MB, 30 s, zip from `infra/lambda/`.
- API Gateway **HTTP API** with `$default` route `$request.path ANY` → Lambda (path-based
  routing in the handler), throttling 100 rps.
- Custom domain `phiggybank.bytester.net` using **existing** ACM cert
  `arn:aws:acm:us-east-2:514723210267:certificate/4807207f-d92e-435e-960a-e99a9a11281f`
  (`*.bytester.net`, us-east-2) + Route53 alias in hosted zone `bytester.net`
  (zone id ZOJJZC49E0EPZ is the AWS alias target, not the bytester zone — look up the
  bytester.net hosted zone id by name).
- SNS topic + SMS subscriptions managed dynamically (Lambda creates/deletes subscriptions
  when adults set phone numbers), topic `phiggy-adult-alerts`.
- Terraform state: S3 bucket `phiggybank-terraform-state-514723210267` (versioned,
  encrypted) + DynamoDB lock table `phiggybank-terraform-locks`. Bootstrap these manually
  (documented in infra/README.md) so the root module can use the backend.
- Tags: `Project=phiggy-bank`, `ManagedBy=terraform`.

## Android app (this repo, package com.bitester.phiggybank)
- Hardcoded `BASE_URL = "https://phiggybank.bytester.net"` in one BuildConfig/constant.
- Compose screens: Login, Register (child/adult checkbox, adult-picker for children),
  ChildHome (big balance, Deposit/Withdraw buttons, recent transactions, notifications badge),
  AdultHome (children list w/ balances, tap → deposit sheet, notifications screen),
  Settings (logout, manage links for children).
- Token in EncryptedSharedPreferences or DataStore; Retrofit + kotlinx.serialization (or
  OkHttp + org.json if simpler); no third-party auth.
- All server calls surface `message` from error JSON in snackbars/dialogs.

## Matching fund (v2)

An **adult** invites a linked child into a *matching fund*: a named savings challenge (e.g.
"Christmas Fund", "Birthday Fund") backed by **preset count dates**. The adult agrees to
match a **percentage of the child's real-world savings increases**, up to a **total dollar
cap**, between a start and an end date. On each count date the app reminds the adult and the
child to count the money in the real-world piggy bank / bank account. After the count the
server calculates the match and tells **both** parties the amount to expect. Once the child
receives the money from the adult, the child deposits it into their Phiggy piggy bank and
marks the match **received**. The server never credits matching money by itself.

### Terms (set by the adult at invite time)
- `name` — display name, 1–60 chars. Defaults by preset: "Christmas Fund" (`christmas`),
  "Birthday Fund" (`birthday`), "Monthly Fund" (`monthly`), "Matching Fund" (`custom`).
- `preset` — one of:
  - `christmas` — count date = **Dec 25** each year inside the term.
  - `birthday` — count date = the child's birthday each year inside the term; the adult
    supplies `birthday` as `MM-DD` at invite time.
  - `monthly` — count date = `countDay` (1–31) each month inside the term (months without
    that day are skipped).
  - `custom` — the adult supplies `countDates`: 1–24 unique `YYYY-MM-DD` dates inside the term.
  The resolved list is stored on the fund as `countDates` (sorted ascending, all within
  `[startDate, endDate]`) and must be non-empty. Example: `christmas`, term 2026-12-01 →
  2027-12-31 yields `["2026-12-25", "2027-12-25"]`.
- `matchPct` integer 1–100 — % of each increase the adult matches.
- `cap` — total cap on matched dollars for the whole fund (min $0.01, max $10,000.00).
- `startDate`, `endDate` — `YYYY-MM-DD`, inclusive. `endDate >= startDate`; `endDate` may
  not be in the past.

### Counting rules
- A count date `D` becomes due on `D` (UTC) and stays open until the next count date after
  `D` (exclusive), or indefinitely if it is the last one. While `D` is open, the **child or
  the fund adult** may record the count for that date. A count therefore always targets
  `countDate` = the latest `countDates` entry ≤ today. If that date already has a count, the
  next count can only be recorded from the next count date. Missed count dates are never
  backfilled.
  - No count date on or before today → 409 `not_count_day` "The first count date is {first}."
  - Latest count date already counted → 409 `already_counted` "The count for {date} is
    already recorded." (append "Next count date: {next}." or "There are no more count dates.")
- `increase = counted − lastCount` (may be 0 or negative); `lastCount = counted` always.
- `potential = floor(increase × matchPct / 100)` cents when `increase > 0`, else 0.
- `room = max(0, cap − matched − pending)`; `match = min(potential, room)`.
- Count status = **`expected`** when `match > 0` (cap reserved in `pending`), else
  **`no_match`** (settled immediately).
- On `expected`, both parties are told the amount to expect:
  - child notification (`match_expected`): the counted amount, increase and the match to
    expect from the adult; "once you have the money, deposit it into your piggy bank and
    mark the match as received."
  - adult notification (`match_expected`) + SMS: the count, the increase and the amount to
    pay the child.
- When the child has received the cash from the adult: the child deposits it into the
  Phiggy piggy bank using the normal deposit endpoint (`POST /transactions`
  `{type:"deposit"}`) and calls `POST /matches/{id}/counts/{countId}/receive`. That moves
  the count from `expected` to **`received`**, adds to `matched` and releases `pending`.
  The adult is notified (`match_received`).
- The fund adult may `decline` an `expected` count (mistake/dispute) → **`declined`**,
  `pending` released, child notified (`match_count_declined`).

### Reminders on count dates
- A daily EventBridge rule (13:00 UTC) invokes the Lambda with the constant event
  `{"source":"phiggy.schedule","task":"count-reminders"}`. For every `active` fund where
  today ∈ `countDates` and today has no count yet (and `lastReminderDate != today`), the
  Lambda writes an in-app notification (`count_reminder`) for the child and the adult, SMSes
  the adult, and sets `lastReminderDate = today` on the fund (conditional on `rev`; no
  duplicates if the job runs twice).
- The app also shows the reminder inline on the dashboards when a count is due.

### Lifecycle
1. adult `POST /matches` → **`invited`**; child notified (`match_invite`, includes the fund
   name/terms).
2. child `POST /matches/{id}/respond` `{accept:true, baseline}` → **`active`**; `baseline` =
   the child's current real-world savings count (≥ 0, 0 allowed) and sets `lastCount` =
   baseline. `{accept:false}` → **`declined`**.
3. active: count recorded (rules above) → count status `expected` / `no_match`.
4. child `receive` (after depositing the cash) → count `received`; adult `decline` → count
   `declined`.
5. fund adult or the child `POST /matches/{id}/cancel` (from `invited` or `active`) →
   **`cancelled`**, all `expected` counts become `declined`, `pending` released; the other
   party is notified (`match_cancelled`).
- `expired` in responses = `today > endDate`. `expected` counts can still be received or
  declined after `endDate` (they were counted in-term). No new count is possible without a
  count date ≤ today.
- Only **one** non-expired `invited`/`active` fund per adult+child pair (409 `match_exists`).
  A child may have funds from several linked adults at once.

### API
| Method | Path | Auth | Body / Notes |
|---|---|---|---|
| POST | /api/v1/matches | ✓ adult | `{childUsername, preset, name?, matchPct, cap, startDate, endDate, countDay?, birthday?, countDates?}` → 201 `{match}`. Child must be linked to the actor (else 403 `forbidden`). `preset` ∈ christmas/birthday/monthly/custom; `birthday` (`MM-DD`) required for `birthday`; `countDay` (1–31) required for `monthly`; `countDates` required for `custom`. The resolved count-date list must be non-empty → else 400 `invalid_request` "The term contains no count dates for this preset." Existing non-expired invited/active fund for the pair → 409 `match_exists`. |
| GET | /api/v1/matches | ✓ | adult → funds they created; child → funds they were invited to. → `{matches:[match]}` newest first (all statuses). |
| POST | /api/v1/matches/{id}/respond | ✓ the invited child | `{accept:bool, baseline?}` → 200 `{match}`. Accept requires `baseline` ≥ 0. Not `invited` → 409 `match_state`; accept after `endDate` → 409 `match_expired`. |
| POST | /api/v1/matches/{id}/count | ✓ the child or the fund adult | `{counted}` ≥ 0 → 200 `{match}`. Not `active` → 409 `match_state`; counting rules/errors above (`not_count_day`, `already_counted`). |
| POST | /api/v1/matches/{id}/counts/{countId}/receive | ✓ the child | `{}` → 200 `{match}`. Count must be `expected` else 409 `match_state`; unknown match/count → 404 `not_found`. |
| POST | /api/v1/matches/{id}/counts/{countId}/decline | ✓ the fund adult | `{}` → 200 `{match}`. Count must be `expected` else 409 `match_state`. |
| POST | /api/v1/matches/{id}/cancel | ✓ the fund adult or child | `{}` → 200 `{match}`. Not invited/active → 409 `match_state`. |

Unknown match id → 404 `not_found` "Matching fund not found."; wrong actor → 403 `forbidden`.

`match` = `{id, name, preset, adultUsername, childUsername, matchPct, cap, matched, pending,
remaining, countDates, startDate, endDate, status:"invited"|"active"|"declined"|"cancelled",
expired:bool, createdAt, acceptedAt?, baseline?, lastCount?, lastCountAt?, counts:[count]}`

`count` = `{id, countDate, counted, previous, increase, match, status:"expected"|"received"|
"declined"|"no_match", recordedBy, recordedAt, receivedAt?, receivedBy?, declinedAt?,
declinedBy?}`

Amounts are decimal strings; timestamps are ISO-8601 UTC strings;
`remaining = max(0, cap − matched − pending)`.

### Storage
- DynamoDB table `phiggy-matches` (on-demand): PK `matchId`. Attrs: adultUsername,
  childUsername, name, preset, createdAtISO, matchPct, capCents, matchedCents, pendingCents,
  startDate, endDate, countDates (list of `YYYY-MM-DD`), status, baselineCents,
  lastCountCents, lastCountAt, acceptedAt, lastReminderDate, rev (int; every update
  conditions on `rev = :rev` and increments it), counts (list of maps: id, countDate,
  countedCents, previousCents, increaseCents, matchCents, status, recordedBy, recordedAt,
  receivedAt, receivedBy, declinedAt, declinedBy). GSIs: `by-adult`
  (PK adultUsername, SK createdAtISO) and `by-child` (PK childUsername, SK createdAtISO),
  projection ALL. Pair-pointer rows (`matchId = "pair:<adult>:<child>"`) prevent duplicate
  concurrent invitations despite GSI consistency delays.
- `matchedCents` grows only on `receive`; `pendingCents` is the sum of `expected` matches.
- IAM for the Lambda role: dynamodb GetItem/PutItem/UpdateItem/Query/**Scan** on the
  matches table (and `index/*`), plus the existing bank tables and SNS permissions.
- EventBridge: `aws_cloudwatch_event_rule` (schedule `cron(0 13 * * ? *)`) → target the
  Lambda with constant input `{"source":"phiggy.schedule","task":"count-reminders"}` and an
  `aws_lambda_permission` for principal `events.amazonaws.com`. The Lambda handler must
  branch on `event.get("source") == "phiggy.schedule"` before HTTP routing and return a
  small JSON summary; it must not require API Gateway fields.

### Android (matching fund UI)
- `Bank.kt`: `Match` / `MatchCount` models incl. `name`, `preset`, `countDates`, count
  `countDate` and new statuses; `Bank.matches` loaded in `reload()` via `GET matches`;
  actions `createMatch` (preset + preset-specific args), `respondMatch`, `recordCount`,
  `receiveMatch(id, countId)`, `declineCount(id, countId)`, `cancelMatch(id)`, plus a
  combined `depositAndReceiveMatch(match, count)` that first posts the normal deposit
  `{type:"deposit", amount: count.match}` to `transactions` and then calls `receive` (so the
  piggy animation runs from the deposit) — errors surface through the snackbar, then reload.
- Child dashboard "Matching funds": invitations (Accept → dialog for the starting count;
  Decline); active funds with name, terms, progress matched vs cap; a **count-day prompt**
  when a count is due (today ≥ an uncounted count date) with "Record count"; `expected`
  matches showing "Match to expect: $X from @adult" with **"Deposit & mark received"**
  (one-tap deposit + receive) and a plain "Mark received"; count history; cancel.
- Adult dashboard "Matching funds": "Start a matching fund" form — child, preset chips
  (Christmas / Birthday / Monthly / Custom), name (pre-filled from preset, editable), match
  %, cap $, start/end dates as `YYYY-MM-DD` (default today, +1 year), preset-specific
  inputs (birthday `MM-DD`; count day 1–31; custom comma-separated dates) and a preview of
  the resolved count dates; per-fund cards with progress, reminder when a count is due,
  "Record count" (adult may count too), `expected` matches with the amount to pay and
  Decline, history, cancel. Declined/cancelled/expired funds shown quietly.
- No new Gradle dependencies. `versionCode` stays 5 — this change ships by commit only, no
  Play release.
