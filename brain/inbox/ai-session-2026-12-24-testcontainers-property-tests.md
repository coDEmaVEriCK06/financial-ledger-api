---
title: "Testcontainers and model-based property tests"
type: ai-session
author: coDEmaVEriCK06
created: "2026-12-24"
updated: "2026-12-24"
tags: [ai-session, testing]
requirements: [FR-1, FR-2, FR-3, FR-4, FR-5, TQ-5]
sources: ["https://github.com/coDEmaVEriCK06/financial-ledger-api/pull/2", "docs/testing/property-tests.md"]
status: draft
---

# Testcontainers and model-based property tests

**Tool / model:** Claude Code. The property tests used Claude Opus 5.6.

**Goal:** Two steps on the fork's test suite. Step 1a: let the Java tests start their own PostgreSQL. Then: add seeded property tests that compare the ledger with an in-memory model, with our own generator and no new dependency.

## What worked

- **Step 1a, Testcontainers** (merged on 2026-12-23). `TestPostgres` starts one PostgreSQL 18 container per test JVM, unless `TEST_DB_URL` names a database. CI keeps its service container only for the checkpoint permissions check.
- **Property tests.** The model was written from ADR-002 and ADR-003. It found no bug in `src/main`: one long run of 2,000 sequences (27,445 operations) and 200 concurrent batches (7,630 operations) had 0 violations.
- **Mutation check.** Eight bugs were put into scratch copies of the code, one at a time. The property tests caught all eight. The missing `FOR UPDATE` was caught in 5 of 5 runs, only by the concurrent test.
- `./mvnw verify` went from 265 to 278 tests, all passing.

## What failed or needed correction

- With the first weights, a default run reached `ALREADY_REVERSED` only 5 times, so requiring it would sometimes have failed by chance. After tuning, the rarest required outcome occurred at least 3 times in each of 20,000 simulated default runs.
- The first check for "at most one posting" counted only the batch, not what its setup had posted. It now counts both.
- The first failure messages repeated whole SQL statements. They now show one line per exception.
- Checkstyle rejected one line that was too long.
- The first report counted runs made before the last edit to the test code, which changed only the text of failure messages, and its long run was two parallel commands. M1 to M5, the five fresh-seed runs and the long run (now one command) were repeated on the final code. All five mutations were caught again and all runs passed.
- An AI review of the pushed code found two problems. The concurrent test did not check that a refusal was justified: a transfer check that wanted twice the money, and a completed key that answered "in progress", both passed it. The operation counts also included steps that sent nothing. Now every concurrent result that posts nothing needs a reason, both bugs are caught, and only operations that were sent are counted.

## What we changed after human review

- The runs above were repeated on request. Hrishabh reviewed the changes in the PR before merging.

## Output

- Testcontainers: [PR #2](https://github.com/coDEmaVEriCK06/financial-ledger-api/pull/2)
- Property tests: [PR #3](https://github.com/coDEmaVEriCK06/financial-ledger-api/pull/3), `LedgerSequentialPropertyTest`, `LedgerConcurrentPropertyTest` and [their description](../../docs/testing/property-tests.md)

## Links

- Related: [[concurrency-testing]], [[idempotency-keys]], [[github-actions-ci]]
