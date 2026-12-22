# ADR-001: Technology stack

## Status

Accepted

- Date: 2026-11-25 (proposed in [PR #31](https://github.com/Oct8Hacker/financial-ledger-api/pull/31))
- Accepted: 2026-11-27, by team review in PR #41
- Amended: 2026-11-29, retry recipe (two-bean retry with an SQLState predicate, agreed in [PR #44](https://github.com/Oct8Hacker/financial-ledger-api/pull/44), recorded in PR #49)
- Owner: Oct8Hacker
- Requirements: FR-2, FR-3, FR-4, IF-2, IF-10, TQ-4, TQ-5, TQ-6, SE-6, SE-7

## Context

The final SRS (v1.0, `docs/SRS_Final.pdf`) fixes what the system must do, but not what it is built with (TBD-8). Every later ADR (concurrency, idempotency, tamper evidence) and the first local-check skill depend on this choice.

What the stack must support:

- **FR-3:** concurrent transfers on the same wallet with no lost updates. Transfers on different wallets should not wait for each other's account locks.
- **FR-4:** ledger rows are never updated or deleted, enforced by the database and not only by application code.
- **TQ-5:** CI runs the tests against a fresh, isolated database on every pull request.
- **TQ-6 / C-1:** money is stored as integers in minor units; the database and the API reject anything else (IF-2: string, decimal, zero and negative amounts get 422).
- **SE-6:** external dependencies sit behind provider interfaces.
- **SE-7:** the API has developer documentation (OpenAPI).

The project brief strongly encourages SQLite; the professor has confirmed that PostgreSQL is allowed ([SQLite vs PostgreSQL](../../brain/resources/sqlite-vs-postgresql.md)).

**Decision drivers:** correctness under concurrent writes, an append-only ledger enforced by the database, built-in transaction support, built-in API documentation, simple local and CI setup, and what all four members can explain at the Stage 4 review.

**Considered options:**

*Database*

1. **SQLite:** nothing to install, one file per database. But only one writer at a time for the whole database, no `GRANT`/`REVOKE`, flexible typing unless tables are `STRICT`, and foreign keys off by default ([SQLite vs PostgreSQL](../../brain/resources/sqlite-vs-postgresql.md), [Database locking](../../brain/resources/database-locking.md)).
2. **PostgreSQL:** row-level locks with `SELECT ... FOR UPDATE`, so only transfers on the same wallet wait for each other's account locks (the final posting step is still shared, see Consequences). Strict types, foreign keys on by default, `REVOKE UPDATE, DELETE, TRUNCATE` on ledger tables, and deferred constraint triggers. Costs: Docker (or a local install) for every member and a service container in CI ([SQLite vs PostgreSQL](../../brain/resources/sqlite-vs-postgresql.md), [CI with GitHub Actions](../../brain/resources/github-actions-ci.md)).

*Language and framework*

1. **Java + Spring Boot:** declarative transactions (`@Transactional`), plain SQL through `JdbcClient`, Flyway migrations on startup, and built-in RFC 9457 `ProblemDetail` support ([Spring Boot for the ledger](../../brain/resources/spring-boot-for-the-ledger.md)); MockMvc for controller tests ([Testing pyramid](../../brain/resources/testing-pyramid.md)). More verbose than the alternatives.
2. **Python + FastAPI:** OpenAPI and validation from type hints, and the repository's tooling already uses Python 3.12 ([CI with GitHub Actions](../../brain/resources/github-actions-ci.md)). Less built-in transaction support.
3. **Node.js (Express/NestJS):** quick to start, but JSON numbers are floats in JavaScript, which works against C-1.

## Decision

We will build the API with **Java 21, Spring Boot 4.2 and PostgreSQL 18**:

- **PostgreSQL 18** (18.7 is the current minor; supported until November 2030), pinned to the same major version in `docker-compose.yml` and CI. PostgreSQL 19 came out on 2026-11-19 but is not yet on Flyway's supported list, so we stay on 18 for now ([Spring Boot for the ledger](../../brain/resources/spring-boot-for-the-ledger.md)). PostgreSQL locks individual rows, which fits FR-3, and it can revoke `UPDATE`/`DELETE` rights on the ledger, which gives FR-4 a stronger guarantee than triggers alone ([SQLite vs PostgreSQL](../../brain/resources/sqlite-vs-postgresql.md)).
- **Java 21 (LTS) and Spring Boot 4.2**, the current Spring Boot release, which supports Java 17 to 27. Spring Boot 3.x is the previous generation, so we start on 4.x. `@Transactional` gives one clear transaction boundary per money movement, and `ProblemDetail` gives RFC 9457 errors (IF-10) ([Spring Boot for the ledger](../../brain/resources/spring-boot-for-the-ledger.md)).
- **Database access through explicit SQL** with Spring's `JdbcClient` (or `JdbcTemplate`), not JPA/Hibernate, so every lock (`SELECT ... FOR UPDATE ... ORDER BY id`) and lock order stays visible in the code ([Database locking](../../brain/resources/database-locking.md)).
- **Money as `long`** in minor units in Java and `BIGINT` in PostgreSQL; never `double` or `float` (C-1).
- **Build:** Maven. **Migrations:** Flyway, with the `flyway-database-postgresql` module, migration files in `src/main/resources/db/migration`. **Lint:** Checkstyle in CI. **OpenAPI:** springdoc-openapi, using the release line that supports Spring Boot 4 (SE-7). **Tests:** JUnit 5 and MockMvc.

SQLite is not chosen because one writer at a time makes every transfer queue, and without `GRANT`/`REVOKE` only triggers protect the ledger, and triggers can be dropped by anyone with schema access ([SQLite vs PostgreSQL](../../brain/resources/sqlite-vs-postgresql.md)). It stays as a fallback behind the storage interface (SE-6).

Python + FastAPI is not chosen because the team prefers Java and Spring's transaction support. Node.js is not chosen because of the float risk for money.

## Consequences

- **Parallelism is partial.** Transfers on the same wallet queue on account row locks taken in ascending ID order ([Database locking](../../brain/resources/database-locking.md)). Transfers on different wallets do their validation and take their account locks in parallel, but they do **not** finish in parallel: [ADR-004](ADR-004-tamper-evidence.md) makes every posting take one global chain-head lock and hold it until commit, covering the reference and business checks, the transaction insert, the HMAC work, the balance changes and the idempotency completion. So the final part of every posting is serialized across the whole ledger, a throughput limit to measure in the load test (TBD-12). ADR-002 (concurrency) records the locking details.
- **Deadlocks and serialization failures are retried, then reported as 503.** With the pgjdbc driver, Spring's default exception translator turns a PostgreSQL deadlock (`40P01`) into `PessimisticLockingFailureException` and a serialization failure (`40001`) into `CannotAcquireLockException`, a subclass of it. PostgreSQL has already rolled the transaction back, so retrying from the start is safe ([Database locking](../../brain/resources/database-locking.md)). We use Spring Framework 7's built-in `@Retryable` (enabled with `@EnableResilientMethods`), set up with two beans per money movement:
  - **Two beans.** An outer posting bean that is **not** `@Transactional` carries `@Retryable` with `maxRetries = 2` (3 attempts in total), a short delay with jitter and a multiplier. Each attempt calls a separate inner bean whose method is `@Transactional(isolation = READ_COMMITTED)`, so every attempt runs in a fresh transaction. Two beans are needed because a call inside one bean bypasses Spring's proxies.
  - **Retry by SQLState only.** The outer `@Retryable` sets a `predicate` (a `MethodRetryPredicate`) that retries only when an `SQLException` in the cause chain has SQLState `40P01` or `40001`, and sets **no** `includes` or `excludes`. Spring applies those type filters before the predicate, so a class filter could stop a wrapped `40P01` or `40001` from reaching it, and Spring's classes do not separate the cases anyway (`40001` becomes `CannotAcquireLockException`). [ADR-002](ADR-002-concurrency.md) section 4 lists what is and is not retried ([Spring resilience reference](https://docs.spring.io/spring-framework/reference/core/resilience.html)).
  - The outer bean must be the outermost call (from the controller, not from inside another transaction); otherwise the retry would wrap a transaction it cannot restart.
  - The idempotency key is claimed in its own earlier transaction (claim-first) and is not retried; only the posting transaction, which also stores the response, is retried ([Idempotency keys](../../brain/resources/idempotency-keys.md)). ADR-003 records the details.
  - After the last attempt fails, the API returns **503** problem details and the client retries later with the same `Idempotency-Key` (final SRS, status code summary).
  - Tests: one integration test forces a real deadlock (two connections locking the same two rows in opposite order) and checks that the exception is `PessimisticLockingFailureException` with SQLState `40P01`; another injects one deadlock into a transfer and checks that it posts exactly once.
- **Transaction traps.** `@Transactional` only works on calls from outside the bean, and by default it rolls back on unchecked exceptions and commits on checked ones ([Spring Boot for the ledger](../../brain/resources/spring-boot-for-the-ledger.md)). So money-moving service methods are called from controllers (never from the same class), and the two kinds of failure are kept apart:
  - **Business rejections are a normal outcome, not an exception.** After the locks are taken, a rule that fails (insufficient funds, currency mismatch, a reused `reference_id`, …) makes the posting method write no ledger entries, store the 422 as the key's `completed` response with the owner-guarded update from ADR-003, and **return** a rejection result. The transaction commits, so the stored rejection survives and a retry replays it (FR-2.10). Only after the commit does the controller turn that result into the 422 problem details.
  - **Everything else throws.** Unexpected errors, a failed guarded update (the claim was taken over) and database failures are unchecked exceptions, so the whole posting, including any stored response, rolls back (FR-3.3). Money-moving methods also declare `rollbackFor = Exception.class`, so a checked exception can never commit a half-finished posting.
  - Ownership fencing is unchanged: the rejection is stored by the same `WHERE key_hash = ? AND owner_token = ? AND status = 'in_progress'` update as a success; if it updates 0 rows the method throws and nothing commits.
- **Strict JSON amounts: `100.5` is never turned into `100`.** Spring Boot 4 uses Jackson 3, and by default Jackson 3 **truncates** `100.5` to `100` (`ACCEPT_FLOAT_AS_INT` is on) and converts the string `"100"` into a number (`ALLOW_COERCION_OF_SCALARS` is on). Both would break IF-2. The app's JSON mapper therefore:
  - disables `ACCEPT_FLOAT_AS_INT`, so a decimal amount fails instead of being truncated (turning off scalar coercion alone does not stop this);
  - sets the coercion for integer fields to fail for string and float input;
  - maps the resulting parse error to **422** problem details.

  Negative tests send the SRS's IF-2 examples (`0`, `-100`, `100000001`, `100.5`, `"100"`, `true`, `null`) plus `1e2` as amounts and expect 422 with nothing posted ([Spring Boot for the ledger](../../brain/resources/spring-boot-for-the-ledger.md), [Representing money](../../brain/resources/representing-money.md)).
- **Status codes follow the SRS exactly (IF-2, IF-4, IF-5, IF-10).** One `@ControllerAdvice` turns every error into problem details that list the bad fields as JSON Pointers, replacing Spring's defaults (a 400 for every validation failure):
  - any invalid `amount` (wrong type, `null`, decimal, zero, negative, over 100,000,000) → **422**;
  - unknown fields and missing required fields → **422**. Jackson 3 ignores unknown fields by default (`FAIL_ON_UNKNOWN_PROPERTIES` is off), so the app turns it back on (TQ-4, [Input validation and security](../../brain/resources/input-validation-security.md));
  - malformed JSON, or a wrong type in any field other than `amount` → **400**.
- The app's database role must not own the ledger tables, otherwise it could grant itself `UPDATE`/`DELETE` again. Flyway runs as the owner role; the app runs as a separate role with `INSERT`/`SELECT` only on the ledger.
- Every member needs JDK 21 or newer and Docker; the Maven wrapper downloads Maven, and Docker Compose runs PostgreSQL 18.
- CI keeps the Python jobs for the brain and skill validators, and adds a Java job: `mvn verify` with Checkstyle and the tests against a PostgreSQL 18 service container with a `pg_isready` health check. Flyway applies the schema when the app starts ([CI with GitHub Actions](../../brain/resources/github-actions-ci.md)).
  - *Note, 2026-12-23:* the Java tests now start their own PostgreSQL 18 with Testcontainers, locally and in CI (TQ-5). The CI service container stays only for the checkpoint permissions check.
- Concurrency tests cannot use the "wrap each test in a transaction and roll back" approach (this includes Spring's `@Transactional` test rollback); they need a real fresh database or cleared tables ([SQLite vs PostgreSQL](../../brain/resources/sqlite-vs-postgresql.md), [Concurrency testing](../../brain/resources/concurrency-testing.md)).
- Tests use JUnit 5; tagging each test with the requirement it proves uses JUnit tags instead of the pytest markers proposed in [Concurrency testing](../../brain/resources/concurrency-testing.md).

**Confirmation:** the skeleton app starts against PostgreSQL 18 in CI with Flyway migrations applied; `GET /v1/health` runs a read-only query (TBD-6); the OpenAPI document is generated; a test shows the app role gets a permission error on `UPDATE`/`DELETE` of a ledger row; tests show every IF-2 example amount and an unknown field each get 422, and malformed JSON gets 400; the deadlock tests above pass; and a stored rejection is replayed: reject a transfer for insufficient funds, fund the wallet, retry with the original key and payload, and expect the original 422 with no transfer posted (FR-2.10).

**Revisit when:** members cannot run Docker or a JDK reliably, the course requires SQLite, Spring's validation or error handling cannot meet IF-1 to IF-10, or Flyway adds PostgreSQL 19 support (move up then).

## References

- [Spring Boot for the ledger](../../brain/resources/spring-boot-for-the-ledger.md)
- [SQLite vs PostgreSQL](../../brain/resources/sqlite-vs-postgresql.md)
- [Database locking](../../brain/resources/database-locking.md)
- [CI with GitHub Actions](../../brain/resources/github-actions-ci.md)
- [Concurrency testing](../../brain/resources/concurrency-testing.md)
- [Testing pyramid](../../brain/resources/testing-pyramid.md)
- [Input validation and security](../../brain/resources/input-validation-security.md)
- [Representing money](../../brain/resources/representing-money.md)
- [Idempotency keys](../../brain/resources/idempotency-keys.md)
- [ADR-003: Idempotency keys and reference IDs](ADR-003-idempotency.md)
- [ADR-004: Tamper evidence](ADR-004-tamper-evidence.md)
- [Final SRS v1.0](../SRS_Final.pdf) (entry point: [docs/srs.md](../srs.md)): FR-2, FR-2.10, FR-3, FR-3.3, FR-4, IF-1 to IF-10, TQ-4, TQ-5, TQ-6, SE-6, SE-7, TBD-6, TBD-8
- Spring Framework: [Rolling back a declarative transaction](https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/rolling-back.html)
