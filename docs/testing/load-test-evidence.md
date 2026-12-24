# Stage 3 load-test evidence

## NFR-3 reconciliation latency

The SRS target is a full reconciliation response in under five seconds with 100,000 ledger entries. The [benchmark harness](../../scripts/benchmark_reconciliation.py) uses a single HTTP client and a disposable PostgreSQL database seeded with 50,000 deposits across 100 INR and USD wallets. It times each request through the complete response body. Each response must return HTTP 200 with `ok`, pass all four reconciliation checks, and match the expected wallet count and currency totals. The setup and reproduction commands are in the [benchmark guide](reconciliation-benchmark.md).

| Tester and run | Measured revision | First request (s) | Repeat requests (s) | Repeat median (s) | Slowest (s) | Valid responses under 5 s |
|---|---|---:|---|---:|---:|---:|
| Om, first run | `592f670` | 1.944 | 1.604, 1.595, 1.559, 1.632, 1.200 | 1.595 | 1.944 | 6/6 |
| Om, second run | `592f670` | 2.094 | 1.623, 1.590, 1.817, 1.644, 1.422 | 1.623 | 2.094 | 6/6 |
| Aryan, reproduction | `93178c2` | 0.931 | 0.669, 0.669, 0.633, 0.647, 0.523 | 0.647 | 0.931 | 6/6 |
| Taneesh, reproduction | `f67bba6` | 1.392245 | 1.176834, 1.098828, 1.009367, 0.987035, 0.837761 | 1.009367 | 1.392245 | 6/6 |

- **Om** ran on Windows 11 build 26300 with a Ryzen 7 7840HS, 16 logical processors and 15.2 GiB usable RAM. He used JDK 25.0.1, Docker 29.7.2 and PostgreSQL 18.7. [Merged benchmark and raw timings](reconciliation-benchmark.md#first-laptop-run)
- **Aryan** ran on Windows 11 build 26300 with JDK 25.0.1, Docker 29.7.2 and PostgreSQL 18.7. [Reproduction in the PR review](https://github.com/Oct8Hacker/financial-ledger-api/pull/54#pullrequestreview-6101602367)
- **Taneesh** ran on 29 November 2026 (IST) on Windows 11 build 26300 with a Ryzen 7 8845HS, 16 logical processors and 15.3 GiB RAM. He used Temurin JDK 21.0.12.1, Docker 29.9.3 and PostgreSQL 18.7. Docker had 16 CPUs and 7.4 GiB RAM available. Maven packaged `f67bba6` from a temporary checkout. The benchmark exited successfully and its container was removed.

**All 24 requests** passed all four checks and stayed under five seconds across the four runs. The slowest was 2.094 s.

The shared test helper was rechecked on `fa1b756`. All six requests over 100,000 entries passed all four checks, and the slowest response was 2.379 s.

## NFR-1 and NFR-2 transfer workloads

Both runs used the packaged API at `fa1b756` on 29 November 2026 (IST). The test laptop ran Windows 11 build 26300 on a Ryzen 7 8845HS with 16 logical processors and 15.3 GiB RAM. It used Temurin JDK 21.0.12.1, Docker Engine 29.9.3 and PostgreSQL 18.7. Docker had 16 CPUs and 7.4 GiB memory. Each run used a fresh disposable database and loopback HTTP. Timings cover the request through the complete response body. P95 is the nearest-rank percentile over all responses for that workload.

- **NFR-1.** Ten clients each sent 100 transfers of 100 minor units against their own funded INR wallet pair, for 1,000 total requests. Each request used a fresh idempotency key and reference. Each sender began with 10,000 minor units and each recipient with zero.
- **NFR-2.** A burst of 100 clients each attempted a 100-minor-unit debit from the same INR wallet. The sender started with 5,000 minor units, so exactly 50 successful postings and 50 insufficient-funds rejections were expected.

| Requirement | Run | Response counts | P95 (ms) | Maximum (ms) | Verdict |
|---|---:|---|---:|---:|---|
| NFR-1 · p95 under 200 ms | 1 | 1,000 × 201 | 323.917 | 556.216 | Target missed |
| NFR-1 · p95 under 200 ms | 2 | 1,000 × 201 | 331.476 | 601.253 | Target missed |
| NFR-2 · one-wallet correctness | 1 | 50 × 201, 50 × 422 insufficient funds | 1,131.970 | 1,173.829 | Pass |
| NFR-2 · one-wallet correctness | 2 | 50 × 201, 50 × 422 insufficient funds | 990.703 | 1,016.252 | Pass |

Both NFR-1 runs posted exactly two ledger entries per success and delivered the expected balances across all ten wallet pairs. Both NFR-2 runs added exactly 100 ledger entries and finished with balances of zero and 5,000. There were no lost updates or overdrafts. All four reconciliation checks passed after each workload.

### Reproduce the transfer workloads

Build the jar as described in the [end-to-end results](e2e-results.md#reproduce). Use the [Stage 3 runner](../../scripts/verify_stage3.py) to capture both verdicts as JSON.

```bash
python scripts/verify_stage3.py target/financial-ledger-api-0.0.1-SNAPSHOT.jar --suite load
```

The runner returns exit code 1 when a measured target fails. Both workloads are reported before that exit when their correctness checks complete.

## NFR-1 diagnostic follow-up

Taneesh-Bhojawala ran the diagnostic on 30 November 2026 (IST) against [`6c91908`, the `v0.3` revision](https://github.com/Oct8Hacker/financial-ledger-api/tree/6c91908b141cdc6e43738ec8b9c52603cea72bbd). The laptop ran Windows 11 build 26300 on a Ryzen 7 8845HS with 16 logical CPUs and 15.3 GiB RAM, with Temurin JDK 21.0.12.1, Docker 29.9.3, and a fresh PostgreSQL 18.7 container.

Ten clients each sent 100 transfers of 100 minor units using ten separate INR wallet pairs, for 1,000 timed requests. All 1,000 returned HTTP 201, final balances matched, and reconciliation passed. HTTP latency was **177.1998 ms p95** and **314.1568 ms maximum**.

During the workload, a separate worker queried PostgreSQL’s `pg_stat_activity` for active application sessions waiting on a lock during the chain-head `SELECT ... FOR UPDATE`. It waited 150 ms after each query, so the sampling interval also included `psql` execution time. There were 28 snapshots. All 27 snapshots with active database work showed a chain-head lock wait, with up to eight sessions waiting at once.

The original JSON contains aggregate counts and timings. Individual request timings and timestamped lock snapshots are unavailable. [Original diagnostic output](evidence/nfr1-lock-diagnostic.json)

[ADR-004](../adr/ADR-004-tamper-evidence.md) records that postings on different wallets still share the chain head and hold its lock through commit. The samples identify where requests queued. The contribution of lock waits to the earlier 323.917 ms and 331.476 ms p95 measurements remains unmeasured.

The diagnostic run met the target once. The [annotated `v0.3` tag](https://github.com/Oct8Hacker/financial-ledger-api/tree/v0.3) records NFR-1 as a known gap. The under-200 ms p95 target and both recorded misses remain in the release record. Taneesh-Bhojawala owns the Stage 4 investigation. The next measurement is how much time transfers spend waiting for and holding the lock during repeated ten-client runs.

That measurement was made on 25 December 2026 on a different laptop, running Linux: [Where transfer latency comes from](latency-analysis.md). Its numbers cannot be compared directly with the Windows results on this page.

## TBD-12 idempotency lease

Direct claim-to-completion and ownership takeover measurements remain planned. The table reports client-visible HTTP latency. The configured 30-second lease starts at claim time, so its validation needs timing evidence for claim ownership and posting completion under load.
