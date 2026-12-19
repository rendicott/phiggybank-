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
