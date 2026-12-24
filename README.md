# Financial Ledger & Digital Wallet API

A digital wallet backend built on a tamper-evident, double-entry ledger. Every balance is backed by ledger entries, and every movement of money is one debit and one credit written in a single database transaction. Transfers are safe to retry and safe to run concurrently.

**Stack:** Java 21, Spring Boot 4.2, PostgreSQL 18, explicit SQL with JdbcTemplate, Flyway.

## What it does

- Creates users and their wallets: at most one INR and one USD wallet per user.
- Deposits money into a wallet from a system funding account.
- Transfers money between two wallets of the same currency.
- Reverses a transfer, once and in full (admin only). The original entries stay in place.
- Lists the ledger entries of a wallet, page by page.
- Checks the whole ledger on request (admin reconciliation).

Amounts are integers in minor units (paise or cents), never floats.

| Method and path | Purpose | Required header |
|---|---|---|
| `POST /v1/users` | Create a user | |
| `POST /v1/wallets` | Create a wallet | |
| `GET /v1/wallets/{walletId}` | Read a wallet and its balance | |
| `GET /v1/wallets/{walletId}/transactions` | List a wallet's ledger entries | |
| `POST /v1/wallets/{walletId}/deposits` | Deposit into a wallet | `Idempotency-Key` |
| `POST /v1/transfers` | Transfer between wallets | `Idempotency-Key` |
| `GET /v1/transfers/{transferId}` | Read a transfer by ID | |
| `GET /v1/transfers?reference_id=...` | Read a transfer by its reference | |
| `POST /v1/transfers/{transferId}/reversals` | Reverse a transfer | `X-Admin-Key` |
| `GET /v1/reconciliation` | Check the whole ledger | `X-Admin-Key` |
| `GET /v1/health` | Check the API and its database | |

The running API serves its OpenAPI description at `/v3/api-docs`.

## Architecture

```mermaid
flowchart LR
    client["Client"] --> http["HTTP layer"]
    http -->|"deposit, transfer"| idem["Idempotency"]
    idem --> posting["Posting"]
    http -->|"admin reversal"| posting
    posting --> chain["Hash chain"]
    chain -->|entries| db[("PostgreSQL")]
    posting -->|"transactions, balances"| db
    http -->|"admin reconciliation"| recon["Reconciliation"]
    recon -->|reads| db
    recon -->|reads| files["Checkpoint files, outside the database"]
    writer["Checkpoint writer, separate process"] -->|reads| db
    writer -->|writes| files
```

One deposit or transfer is posted in one Read Committed transaction, in this order:

1. Lock both account rows in ascending ID order, then lock the head of the hash chain.
2. Look up the `reference_id`, then check the business rules, such as sufficient funds.
3. Insert the transaction, then append the debit and the credit to the hash chain.
4. Update both balances, then advance the chain head.
5. Store the response under the idempotency key as the last write, then commit.

A reversal takes the same locks and writes in the same order, but has no `reference_id` or idempotency key.

More detail: [design document](docs/design.md), [ADR-001 technology stack](docs/adr/ADR-001-technology-stack.md), [ADR-002 concurrency](docs/adr/ADR-002-concurrency.md), [ADR-003 idempotency](docs/adr/ADR-003-idempotency.md), [ADR-004 tamper evidence](docs/adr/ADR-004-tamper-evidence.md).

## Guarantees

| Guarantee | How it is enforced | Decision or evidence |
|---|---|---|
| Double entry | Each posting writes one debit and one credit of the same amount and currency in one transaction. A unique constraint allows at most one of each per transaction. | [Schema](src/main/resources/db/migration/V2__ledger_schema.sql), [ADR-002](docs/adr/ADR-002-concurrency.md) |
| No wallet overdraft | The balance is checked while the account row is locked. A database `CHECK` constraint also rejects a negative wallet balance. | [ADR-002](docs/adr/ADR-002-concurrency.md), [load test](docs/testing/load-test-evidence.md#nfr-1-and-nfr-2-transfer-workloads) |
| Append-only ledger | The app's database role has no `UPDATE`, `DELETE` or `TRUNCATE` on entries or transactions. Corrections are new reversal transactions. | [Two database roles](#two-database-roles), [schema grants](src/main/resources/db/migration/V2__ledger_schema.sql) |
| Tamper evidence | Each entry carries an HMAC-SHA256 over its contents and the previous hash. Checkpoints of the chain are kept outside the database. | [ADR-004](docs/adr/ADR-004-tamper-evidence.md), [checkpoint operations](docs/checkpoints.md) |
| Idempotency | A retry with the same `Idempotency-Key` gets the stored response for 24 hours. A `reference_id` is unique permanently, so it still blocks a second posting after the key expires. | [ADR-003](docs/adr/ADR-003-idempotency.md) |
| Reconciliation | Four checks run in one Repeatable Read snapshot: currency totals, wallet balances, transaction pairs and the hash chain. | [Reconciliation](docs/reconciliation.md), [FR-5 walkthrough](docs/fr-5-walkthrough.md) |

Limits of the tamper evidence, from [ADR-004](docs/adr/ADR-004-tamper-evidence.md):

- Tampering is detected, not prevented.
- If someone deletes entries newer than the last checkpoint and also rewinds the chain head, the hash chain cannot detect it.
- A leaked HMAC key removes the assurance the hashes give.

## Results

| Measurement | Result | Target | Verdict |
|---|---|---|---|
| [Reconciliation of 100,000 entries](docs/testing/load-test-evidence.md#nfr-3-reconciliation-latency) | Slowest of all 30 recorded requests: 2.379 s | Under 5 s | Met |
| [100 concurrent debits on one wallet](docs/testing/load-test-evidence.md#nfr-1-and-nfr-2-transfer-workloads) | Exactly 50 succeed and 50 are rejected in both runs, with no overdraft | Exactly 50 succeed | Met |
| [Transfer p95 with 10 clients](docs/testing/load-test-evidence.md#nfr-1-and-nfr-2-transfer-workloads) | 323.9 ms and 331.5 ms | Under 200 ms | **Missed** |
| Java tests, from `./mvnw verify` | 278 run, 0 failures, 0 errors, 0 skipped | All pass | Met |
| [Property tests](docs/testing/property-tests.md), one long run against an in-memory model | 0 violations in 2,000 random sequences (27,445 operations) and 200 concurrent batches (7,630 operations) | 0 violations | Met |

The transfer latency target is not met. A later [diagnostic run](docs/testing/load-test-evidence.md#nfr-1-diagnostic-follow-up) measured a p95 of 177.2 ms and showed requests waiting for the chain-head lock. The cause of the two misses is not yet established.

## Run it locally

You need JDK 21 or newer and Docker. Maven is not needed: the Maven wrapper downloads it.

1. Build, lint and run the tests (`.\mvnw.cmd` in PowerShell). Docker must be running, but you don't need `docker compose up`: the tests start their own PostgreSQL 18 with Testcontainers.

   ```
   ./mvnw verify
   ```

2. Start PostgreSQL 18 for the API (creates the `ledger` and `ledger_test` databases on first start):

   ```
   docker compose up -d --wait db
   ```

3. Set `LEDGER_HMAC_KEY` and a separate `LEDGER_ADMIN_KEY` from your protected key store, then start the API on port 8080. For a new ledger, generate 32 random bytes once and store them as standard padded Base64. Reuse that key on every restart. See [checkpoint operations](docs/checkpoints.md) and the [admin reconciliation endpoint](docs/reconciliation.md).

   ```
   ./mvnw spring-boot:run
   ```

4. Check it:

   ```
   curl -i http://localhost:8080/v1/health
   ```

   `200 {"status":"ok","database":"ok"}` means the API is up and can read from the database. A `503` with problem details means the database is not reachable.

The database settings default to local-only test values that match `docker-compose.yml`. To change them, set `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `DB_APP_USERNAME` and `DB_APP_PASSWORD` (see [`.env.example`](.env.example)). `TEST_DB_URL` is optional: set it to run the tests against an existing database instead of Testcontainers.

### Two database roles

Two database roles are used: Flyway runs migrations as the owner role (`DB_USERNAME`), and the app connects as its own role (`DB_APP_USERNAME`). The app role can read and insert ledger entries and transactions but can never update, delete or truncate them (FR-4.1).

- **Created once.** Before each migration, the app creates its role if it doesn't exist yet, with `DB_APP_PASSWORD` (any characters are fine). The role name must be lower-case letters, digits and underscores.
- **Never changed by a migration.** The role is shared by every database on the server (for example `ledger` and `ledger_test`), so an existing role keeps its password. To rotate it, run `ALTER ROLE <name> PASSWORD '...'` as the owner, then restart the app with the new `DB_APP_PASSWORD`.
- **Checked every time.** Startup stops with an error if a role with that name already exists but isn't a restricted role: the owner role itself, a superuser, a role with extra privileges, a member of another role, an owner of the database or its tables, or a role that can update, delete, truncate or add triggers to ledger entries or transactions, or change an account's fixed columns (checked before and after the migrations, so stray, PUBLIC and default grants are caught).

## Team and credits

This was a software engineering course project at IIIT Bangalore by four people. The original repository is [Oct8Hacker/financial-ledger-api](https://github.com/Oct8Hacker/financial-ledger-api).

| Member | Main work |
|---|---|
| Aryan Khadgi ([Oct8Hacker](https://github.com/Oct8Hacker)) | ADR-001, ADR-002, schema, wallets, posting service |
| Om Aghera ([OmAghera](https://github.com/OmAghera)) | ADR-004, hash chain and checkpoints, reconciliation |
| Taneesh Bhojawala ([Taneesh-Bhojawala](https://github.com/Taneesh-Bhojawala)) | Testing, CI contributions, load tests |
| Hrishabh Sharrma ([coDEmaVEriCK06](https://github.com/coDEmaVEriCK06)) | ADR-003, idempotency layer, posting-service interface, HTTP layer for deposits, transfers and reversals, `simulate-transfer` skill |

### Post-course extensions

[v1.0](https://github.com/Oct8Hacker/financial-ledger-api/tree/v1.0) and the closing documentation after it (upstream PRs 70 to 73) are the team's work. Changes made in this fork after that are made independently by Hrishabh Sharrma. No feature extensions are merged yet.

- **Testcontainers:** the Java tests start their own PostgreSQL 18, so they need only Docker.
- **[Property tests](docs/testing/property-tests.md):** seeded random operations, checked against an in-memory model of the ledger.

## Development process

- **Project rules:** [`AGENTS.md`](AGENTS.md) has the rules for people and AI agents, the repo layout and how the second brain works.
- **Second brain:** open the [`brain/`](brain/) folder as a vault in [Obsidian](https://obsidian.md). The entry point is [`brain/index.md`](brain/index.md).
- **Agent skills:** [`skills/`](skills/)
- **Requirements:** [Final SRS](docs/srs.md) (SE-1).
- **Decisions:** [`docs/adr/`](docs/adr/)
- **Traceability:** the [traceability matrix](docs/traceability-matrix.md) links requirements to design, code and tests.
- **Defects:** [defect log](docs/testing/defect-log.md)
- **Releases:** [CHANGELOG](CHANGELOG.md)
