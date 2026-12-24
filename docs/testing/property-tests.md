# Property tests for the ledger

The other tests check chosen examples. The property tests make up random operations, predict what the ledger should do with a small in-memory model written from [ADR-002](../adr/ADR-002-concurrency.md) and [ADR-003](../adr/ADR-003-idempotency.md), and compare. They use plain JUnit and their own scratch database, and run as part of `./mvnw verify`.

| Class (in `src/test`, package `posting`) | What it does |
|---|---|
| `LedgerSequentialPropertyTest` | 100 sequences of 1 to 30 steps, one operation at a time |
| `LedgerConcurrentPropertyTest` | 25 batches of about 40 operations on 8 threads, while another thread reconciles repeatedly |
| `LedgerPropertyCheckerTest`, `LedgerPropertyToolsTest` | Tests of the checks, the shrinker, the generator and the model |

## Operations

- Deposits and transfers, including the same wallet, another currency, an unknown wallet and a `reference_id` that another request already used.
- Reversals of a transfer, an already reversed transfer, a deposit, a reversal and an unknown ID.
- Retries: the same key; a new key with the same reference; the same key with another amount; a new key with the same reference and another amount.

Amounts are small fixed values, 100,000,000 (the API maximum), exactly the source balance, or one more than it. Each case has 2 or 3 INR wallets and 1 or 2 USD wallets.

A retry or reversal with nothing earlier to refer to sends nothing. These steps are not counted as operations.

## Checks

After every operation in a sequence:

- **a.** The outcome is the one the model predicts, down to the rejection reason. Any exception is a failure.
- **b.** A same-key retry returns the same status, body bytes and location.
- **c.** Every stored balance equals the model's, and no wallet is negative.
- **d.** Stored balances sum to 0 for each currency.
- **e.** The number of transactions, entries (two each) and the chain head match.

At the end of each sequence:

- **f.** Credits minus debits equals the model's balance for every account.
- **g.** Reconciliation passes all four checks, with a genesis checkpoint and one captured halfway.

The model cannot predict the order of a concurrent batch. There, every result must be a normal one, a key, a reference and a reversed transfer may each post at most once, and the final state must equal the starting state plus exactly the operations that returned a new 201. Checks c to g then apply, and every scan made during the batch must be `ok`.

- **h.** Every concurrent result that posted nothing must be justified, whatever the order was:
  - A key completed in the setup gets only a same-key replay or a payload mismatch.
  - A key first sent in the batch gets exactly one new response. Its other requests get a replay only if their payload is the one that completed the key, and a mismatch only if it is not.
  - A reference replay names the transaction that holds the reference, and the payloads are equal. For `REFERENCE_ID_REUSED` they differ.
  - `ALREADY_REVERSED` needs a reversal of that transfer.
  - `INSUFFICIENT_FUNDS` needs the starting balance minus everything the batch debited from that account to be less than the amount. Otherwise the money was there the whole time.
  - The other rejections must be true of the request itself, such as an unknown wallet.

Both tests count outcomes. A run of 100 or more sequences must reach 14 of them. A run of 25 or more batches must reach six: a new deposit, transfer and reversal, a reference replay, `INSUFFICIENT_FUNDS` and `ALREADY_REVERSED`. In 1,000 batches, at most 6 missed any one of these six.

## Replay a failure

Every run prints its random base seed; case `i` uses the seed base + `i`. A failure prints the violated check, the seed of that case, the operations and the command to replay it, for example:

```
./mvnw test -Dtest=LedgerSequentialPropertyTest -Dledger.property.seed=48131916557116 -Dledger.property.sequences=1
```

With one sequence or one batch, the operations are printed even if the case passes. A failing sequence is shrunk first, with at most 500 replays. A failing batch is not shrunk, and a replay may pass, because the operations are the same but the thread timing is not.

Add the seed of a real bug to `PropertySettings.REGRESSION_SEEDS`, so that both tests always run it.

## Run more

```
./mvnw test '-Dtest=Ledger*PropertyTest' -Dledger.property.sequences=2000 -Dledger.property.batches=200
```

Measured with this one command on 2026-12-24, base seed 102247260204846. It took 1 min 25 s in total, including the build:

| Test | Cases | Operations sent | Violations | Time |
|---|---|---|---|---|
| Sequential | 2,000 sequences | 27,445 (3,349 more steps had nothing to refer to) | 0 | 63.0 s |
| Concurrent | 200 batches | 7,630, with 3,895 reconciliation scans | 0 | 14.3 s |

## Do they find bugs?

On 2026-12-24 each of these bugs was put into a scratch copy of the code, one at a time, and only the property tests were run. For M7 and M8 it was only the concurrent test.

| Bug | Caught by | Shrunk sequence |
|---|---|---|
| M1: the credit adds amount + 1 to the stored balance | c, in both tests | Deposit 1 |
| M2: a transfer moves twice the amount, consistently | c, in both tests; in the shrunk sequence a, because the database refuses a negative wallet | Deposit 1, then transfer 1 |
| M3: no insufficient-funds check in a transfer | a, in both tests: the database refuses a negative wallet, so the ledger throws | Transfer 1 from an empty wallet |
| M4: an existing `reference_id` is never found | a, in both tests: the unique constraint refuses it and the ledger throws, or the ledger gives another rejection | Deposit 1, then the same deposit with a new key |
| M5: the chain hashes amount + 1 | g, in both tests | Transfer 1 from an empty wallet, then deposit 1 with the same reference |
| M6: accounts are read without `FOR UPDATE` | a, in the concurrent test only, in 5 of 5 runs: the database refuses a negative wallet | Not shrunk |
| M7: a transfer needs twice its amount in the wallet | h (`INSUFFICIENT_FUNDS`): the money was there the whole time | Not shrunk |
| M8: a completed key answers "in progress" | h (key completed in the setup) | Not shrunk |

M7 and M8 passed the concurrent test before check h was added. One batch catches M7 in 13% of cases (40 of 300) and M8 in 62% (185 of 300), so a default run of 25 batches catches M7 about 97% of the time.

The shrunk sequence depends on the random seed, so another run can end with a different one. In M5 the transfer posts nothing: it stays because the deposit takes its reference from it.

Reconciliation alone cannot see M2, because the entries and the balances agree with each other. M3, M4 and M6 were stopped by a database constraint, so no wrong data was committed; the tests report the exception.
