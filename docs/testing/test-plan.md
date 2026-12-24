# Stage 3 test and CI plan

The [final SRS](../SRS_Final.pdf), especially sections 4–7, defines the acceptance criteria. Existing coverage was checked against `8206d5b`. Use a fresh PostgreSQL 18 database for integration and system tests. Create disposable users and wallets with integer amounts. Use the app database role for normal operations and create fixtures with a test-only connection where necessary.

## TQ-1 through TQ-6

| Test ID | Requirement and scenario | Acceptance criteria | Coverage and next evidence |
|---|---|---|---|
| UNIT-01 | TQ-1, FR-1.9–FR-1.11. Check the posting calculation and balanced pair for both currencies. | Debit and credit have the same positive integer amount in one currency. The two balance deltas offset exactly. Reject an unbalanced pair and a debit that would overdraw a wallet. | Schema and reconciliation tests cover related invariants. Posting calculations and balance assertions are planned as the posting code lands. |
| UNIT-02 | TQ-1, FR-2.3. Canonicalize and hash the key and fingerprint the validated request. | Equivalent key spellings hash identically. Field order leaves the fingerprint stable. A changed amount, wallet or reference changes it. Key hash and request fingerprint are distinct. | `IdempotencyKeyTest`, `RequestFingerprintTest`. |
| INT-01 | TQ-2, FR-3.3. Force a posting failure after a balance update inside the transaction. | Both balances, ledger entries and chain head remain as before. A rolled-back request leaves no stored success response. | `LedgerChainIntegrationTest#aChainFailureMarksTheWholePostingRollbackOnly` checks the chain-level rollback. The posting-level regression is in [W3](https://github.com/Oct8Hacker/financial-ledger-api/pull/55). |
| NEG-01 | TQ-4, FR-1.11, FR-2.6–FR-2.7. Attempt an overdraft, a transfer with insufficient funds, and a cross-currency transfer. | Database constraints prevent a negative customer balance. The API rejects the business requests with 422 and no new ledger entries or balance changes. | `LedgerSchemaTest#customerWalletCannotGoNegative` covers the constraint. Posting tests are in W3. API evidence is planned. |
| NEG-02 | TQ-4, FR-2.4–FR-2.10, IF-6–IF-7. Try malformed IDs, missing or malformed keys, a changed payload after completion, and a duplicate while in progress. | Malformed IDs and keys return 400. Completed-key mismatch returns 422. A live duplicate returns 409. Rejections preserve the original claim or response and do not post. | `IdempotencyKeyTest` and `IdempotencyClaimIntegrationTest` cover parsing and claim outcomes. HTTP assertions are planned with [W7](https://github.com/Oct8Hacker/financial-ledger-api/pull/53). |
| NEG-03 | TQ-4, FR-3.1–FR-3.5. Send simultaneous debits against one sender and transfers in opposite directions. | Final balances agree with an allowed sequential order. There are no lost updates, negative wallet balances or ledger chain forks. | Posting integration cases are in W3. HTTP and load evidence are planned. |
| CI-01 | TQ-5, NFR-11. Build and verify on every push and PR with disposable PostgreSQL. | Maven, Python tests, validators, lint and the PR secret scan report through CI. Java and Python XML reports are downloadable when generated. | The push and PR workflow and fresh database are merged. Report publishing is added in this change. |
| MONEY-01 | TQ-6, IF-2, IF-13, NFR-6. Exercise 1 and 100,000,000 minor units, exact sums and invalid amounts. | Accepted amounts remain integers through the API, balances and ledger. Zero, negatives, overflow of the API limit, decimals and wrong JSON types return 422 with no posting. | The schema uses integer amounts. `ReconciliationIntegrationTest#verifiesPostedPairAndIncludesEmptyWallet` checks exact totals. Full HTTP boundary cases are planned with W7. |

[Property tests](property-tests.md) add random sequences and concurrent batches of deposits, transfers, reversals and retries, compared with an in-memory model (FR-1 to FR-5).

## System tests for TQ-3

Run against the packaged API and its disposable database. Save the request outcome and check the resulting balances and history after each scenario. The [recorded run](e2e-results.md) links the results and reproduction command.

| Test ID | Flow | Acceptance criteria | Coverage |
|---|---|---|---|
| E2E-01 | FR-1. Create a user and wallet, deposit once, read balance and paginated history. | The wallet starts at zero. The deposit creates one balanced pair against the same-currency funding account. The history shows the wallet side and follows the cursor without duplicates. | Passed at `fa1b756`. |
| E2E-02 | FR-2. Post a transfer, replay it with the same key, try a new key with the same reference, and look up the transfer by reference. | The first response is 201. Same-key replay preserves the original status, body bytes and `Location`. Same reference and payload with a new key returns the original transaction as 200. Exactly one posting changes balances. | Passed at `fa1b756`. |
| E2E-03 | FR-3, NFR-4. Send simultaneous debits with limited funds. Restart the API with the same database after a successful posting. | Committed balances and entries are exact and survive the restart. Rejected debits leave balances and ledger unchanged. | Passed at `fa1b756`. |
| E2E-04 | FR-4. Reverse a transfer with the admin key, repeat the reversal, and read the original transfer. | Exactly one reversal posts the original amount in the opposite direction. The original remains immutable and reports its reversal. A repeated reversal returns 422, a missing or wrong admin key returns 401, and mutation methods return 405. | Passed at `fa1b756`. |
| E2E-05 | FR-5. Reconcile a clean live flow. Exercise auth and a mismatch or incomplete scan in controlled fixtures. | A clean scan returns 200 `ok` with all four checks. A completed mismatch returns 200 `mismatch`. A scan that cannot complete returns problem details with a 5xx status. None changes ledger data. | Passed at `fa1b756`. |

## Requirement tags and evidence

Use JUnit `@Tag("FR-…")`, `@Tag("TQ-…")` or the applicable SRS ID. Put the tag on the method for an individual assertion. Use a class tag when every test in the class covers that requirement. In the [traceability matrix](../traceability-matrix.md), link the requirement, issue, PR, test class or method, skill and brain note as specified in SRS §7.3 (SE-5). Link the CI run that exercised the test. Record an absent implementation as planned.

The [CI workflow](../../.github/workflows/ci.yml) publishes `java-test-results` from Maven Surefire and `validator-test-results` from pytest. Download them under **Artifacts** in the Actions run. A failing test still fails the job and its generated report is uploaded when the run continues. A failure before reports are generated leaves the job log as evidence. Check the discussion and matching commit on the PR before treating a result as current.

## Stage 3 workloads and skill evaluation

- **NFR-1.** Prefund wallet pairs and measure 1,000 transfer requests across 10 concurrent clients. Record whether the full HTTP p95 is under 200 ms, the response counts by status, and the environment. Count and report unexpected failures separately.
- **NFR-2.** Submit 100 concurrent transfers from one wallet with distinct keys and references. Compare the successful postings with the sender and recipient balance deltas and verify zero lost updates or negative wallet balances. Reconcile after the run.
- **TBD-12.** Record claim-to-completion times and any healthy claims taken over under the concurrent workloads. Compare them with the 30-second lease. Keep client latency and lease duration as distinct measurements.
- **NFR-3.** Run the single-client reconciliation benchmark over 100,000 ledger entries. See the [recorded NFR-1, NFR-2 and NFR-3 results](load-test-evidence.md).
- **SK-1.1–SK-1.6, TQ-7.** For the `simulate-transfer` evaluation, create and fund two same-currency wallets with 1,000 and 100 minor units. Transfer 300 and replay with the same key. Check balances of 700 and 400 after both responses. Then issue two concurrent transfers of 500 from the first wallet using distinct keys and references. Expect one success, one insufficient-funds rejection, and final balances of 200 and 900. Reconcile and record a pass or fail for each step with the admin key kept out of output. Evaluate once the full API flow is available and record the results in [skill evaluations](skill-evaluations.md).

Record significant defects and their regression evidence in the [defect log](defect-log.md).
