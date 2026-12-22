---
name: local-check
description: Confirm that the Financial Ledger API works on a team member's machine. Builds the project, runs the automated tests, starts the local server, calls the read-only GET /v1/health and GET /v1/reconciliation endpoints and reports pass or fail for each step. Use when someone says "local-check", "does it run on my machine", before opening a pull request, before a stage submission, or during the Stage 4 live demo.
compatibility: Needs JDK 21 or newer, Docker with Docker Compose, curl and bash (Git Bash on Windows). Maven is not needed; the Maven wrapper in the repository downloads it.
---

# local-check

Prove, step by step, that the project builds, passes its tests, starts, and answers a real read-only request on this machine (SDLC section 3, SRS SK-2).

## Inputs
- None required. Run from anywhere inside the repository.
- *Optional:* `--port N` (1 to 65535) when port 8080 is taken (the script checks this in preflight). A missing or invalid value stops the script with exit code 2.
- *Optional:* `--keep-running` to leave the server (and the database) up after a **fully successful** run, for example for a demo. After a failure or an interruption everything this run started is stopped anyway.

## Steps
1. **Run the script** from the repository root:
   ```
   bash skills/local-check/scripts/local-check.sh            # add --port 8081 if 8080 is busy
   ```
   It runs these steps in order, with a time limit on each, and writes each step's full output to `target/local-check/step-N.log`:

   | Step | What it does | Passes when |
   |---|---|---|
   | 0 Preflight | Checks `java -version` (21 or newer), that Docker points at the **local** engine and is running, that no JVM/Maven options set Spring or database settings, and that the port is free; starts PostgreSQL 18 with `docker compose up -d --wait db` and reads its local port | everything is present, local and healthy; lists any database variables it is ignoring |
   | 1 Build | `./mvnw -B -DskipTests package` (limit 5 min) | exit code 0 and an application jar in `target/` |
   | 2 Tests | `./mvnw -B verify`: Checkstyle and every test, against the `ledger_test` database (limit 10 min, TQ-5) | exit code 0; reports run / failed / errors / skipped counts and failed test names |
   | 3 Start server | Runs the jar on the chosen port with your `LEDGER_HMAC_KEY` and `LEDGER_ADMIN_KEY` from the environment or `.env`, or else throwaway keys for this run (NFR-8, never printed); uses your `LEDGER_CHECKPOINT_DIR` as it is, never writing to it; otherwise points it at the script-managed `.local/checkpoints` and, if that folder is empty, publishes the genesis record atomically without replacing an existing file | the port answers within 60 s and the process is alive; fails if only one of the two keys is set or the managed folder cannot be prepared |
   | 4 Read-only API | `GET /v1/health` (a read-only database query, SRS section 4.1, TBD-6), then `GET /v1/reconciliation` with the admin key (FR-5, never changes data, FR-5.10). Both requests go to `127.0.0.1` only, with `curl -q --noproxy '*'`, so no curl config file or proxy setting applies | health is 200 with `"status":"ok"` and `"database":"ok"`, and reconciliation is 200 with `ok`. A `mismatch` in `currency_totals`, `wallet_balances` or `transaction_balance` fails whatever the keys. A `hash_chain` failure fails with your own keys. With throwaway keys it is `INCONCLUSIVE` only when its reason is `hash_mismatch`, because entries hashed with another key look the same as tampering; a structural break (`sequence_gap`, `predecessor_mismatch`, `head_mismatch`, a checkpoint problem) fails |
   | 5 Report | Stops the server (unless `--keep-running`), stops the database container only if this run started it, prints the report | exit code 0 if every step passed, 3 if step 4 was inconclusive, 1 otherwise |

   When a step fails, every later step is reported `SKIP`, so the report shows which step broke (SK-2.2).

   **Local database settings.** For steps 1 to 3, the script replaces `DB_URL` and `TEST_DB_URL` with the Docker Compose database URLs and passes the server URL on its command line. It removes `SPRING_APPLICATION_JSON` and variables with the prefixes `SPRING_DATASOURCE_`, `SPRING_FLYWAY_`, `SPRING_CONFIG_` and `SPRING_PROFILES_`. Matching ignores case and treats dots and hyphens as underscores. This covers `SPRING_DATASOURCE_HIKARI_JDBCURL`, `spring_datasource_url` and `spring.datasource.url`. It also clears `MAVEN_ARGS` so inherited Maven arguments cannot override the test database.

   Preflight rejects a remote Docker host or Spring and database settings supplied in `JAVA_TOOL_OPTIONS`, `_JAVA_OPTIONS`, `JDK_JAVA_OPTIONS` or `MAVEN_OPTS` before the build, test and server steps. The Java version check runs with the three JVM option variables removed. Those variables are also removed from the JVMs started by the check. The report lists variable names only.

   **Cleanup always happens.** On success, failure, Ctrl-C or termination the script stops what it started: the command a step was running, the server, and the database container if this run started it. A database that was already running is left running. Every JVM the run starts carries a marker (`-Dlocalcheck.run=...`), so cleanup stops only those processes. An interrupted run prints `RESULT: INTERRUPTED at step N` and exits with 130.
2. **Read the report** and pass it on unchanged. For a failure, open the named log file and quote the relevant lines (the first `[ERROR]`, the failed test, or the last lines of the server log). Typical causes:
   - Step 0: Docker Desktop not running, JDK too old, or the port busy (rerun with `--port`).
   - Step 1: a compile error.
   - Step 2: a failing test or a Checkstyle violation.
   - Step 3: the database settings or a port conflict; see `step-3.log`.
   - Step 4: first read `reconciliation-body.json`: the failed checks and their reasons, or the problem details of a 503. A 503 can mean the database is unreachable or the checkpoint archive is missing (L25). A `mismatch` with your own keys can mean entries written with an older key, but also missing or modified ledger data, so find the cause before changing anything. `INCONCLUSIVE` means the only failure was a `hash_mismatch` under throwaway keys: set your own keys in `.env` and run again to get a verdict.
   - Resetting deletes data. Only for a local database you intend to throw away, and only once you understand the failure, `docker compose down -v` removes the Compose volume, and with it every local user, wallet and ledger entry. The skill never suggests it on its own.
3. **Do not fix anything as part of this skill.** Report what broke; fixing is a separate task.

## Report format
```
local-check  2026-11-26 18:02  (MINGW64_NT-10.0-26300, java version "25.0.1")
[PASS] 0 Preflight          3s  Java 25, local Docker, PostgreSQL 18 on localhost:5432, port 8081 free
[PASS] 1 Build             14s  target/financial-ledger-api-0.0.1-SNAPSHOT.jar
[PASS] 2 Tests             41s  9 run, 0 failed, 0 errors, 0 skipped
[PASS] 3 Start server       6s  port 8081, keys from .env or the environment, checkpoints in .local/checkpoints
[PASS] 4 Read-only API      1s  health ok; reconciliation ok
RESULT: PASS
```
A failure:
```
[PASS] 0 Preflight          3s  Java 25, local Docker, PostgreSQL 18 on localhost:5432, port 8081 free
[PASS] 1 Build             13s  target/financial-ledger-api-0.0.1-SNAPSHOT.jar
[FAIL] 2 Tests             38s  9 run, 1 failed, 0 errors, 0 skipped: HealthControllerTest.returnsOkWhenTheDatabaseAnswers
[SKIP] 3 Start server
[SKIP] 4 Read-only API
RESULT: FAIL at step 2  (log: target/local-check/step-2.log)
```

## Rules
- Read-only: call only `GET /v1/health` and `GET /v1/reconciliation`. Never call an endpoint that creates or moves money.
- Never print, log or commit the admin key, the HMAC key or database passwords (NFR-8, AGENTS.md rule 3). `.env` is read by name only, never sourced, and the admin key reaches curl on stdin, never on a command line.
- Never edit source files, commit or push. This skill only checks.
- Never point the run at a shared or production database. The script enforces this; do not work around it by editing the script or by running Maven or the jar by hand with other settings.
- Let the script finish or interrupt it with Ctrl-C; never kill it with `kill -9`, which skips cleanup.
- Report what happened. Never mark a step PASS that did not run or that timed out.

## Done when
- [ ] Every step shows PASS, FAIL, INCONCLUSIVE or SKIP with its time
- [ ] A failed step shows its reason and its log file
- [ ] The server is stopped (unless `--keep-running`) and the database container is as it was found
- [ ] The exit code matches the result

## Evaluation (TQ-7)
Before each stage submission, run cases L1 to L17 in `docs/testing/skill-evaluations.md` and record the results there.

## References
- [[sdlc-workflow-requirements]]: the five local-check steps (SDLC section 3) and TQ-7
- [[github-actions-ci]]: CI runs the same `./mvnw verify`, but its tests start their own PostgreSQL with Testcontainers
- [[sqlite-vs-postgresql]]: why the tests need a real PostgreSQL instance
- [[spring-boot-for-the-ledger]]: Spring Boot 4.2, Flyway and the Maven wrapper used by the build
- ADR-001 (`docs/adr/ADR-001-technology-stack.md`): Java 21, Spring Boot 4.2, Maven, PostgreSQL 18
