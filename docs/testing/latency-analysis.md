# Where transfer latency comes from

This measures how much of a transfer's time is spent waiting for the chain-head lock ([ADR-004](../adr/ADR-004-tamper-evidence.md)), what the lock holder does meanwhile, and how fast transfers are without that lock (NFR-1, TBD-12). It then compares the baseline with a prototype that holds the lock more briefly ([A shorter head lock](#a-shorter-head-lock)). It reports findings only.

**These numbers cannot be compared directly with the earlier Windows results** in the [load-test evidence](load-test-evidence.md). The laptop, operating system, Docker setup, load client and warm-up all differ.

## Findings

From the first measurement, on 25 December 2026. At ten clients, each with its own wallet pair, medians of five runs:

- **81.2% of request time was spent waiting for the chain-head lock**: 23.0 ms of a 28.3 ms mean. The five runs ranged from 81.1% to 81.3%.
- **Without the lock, the mean fell from 28.3 ms to 5.3 ms**, p95 from 61.6 ms to 9.0 ms, and throughput rose from 350 to 1,870 requests/s. The 23.1 ms difference in the mean agrees with the 23.0 ms wait that the sampler measured separately.
- **One transfer held the lock for about 2.8 ms**, and some transfer held it in 98% of samples. The holder was idle in transaction, waiting for the application's next statement, for 51.1% of that time. It was running statements for 30.7%, committing for 10.5% and in other waits for 7.5% (medians, so they do not add up to exactly 100%).
- **Adding clients did not add throughput.** The baseline peaked at 453 requests/s with two clients and fell to 337 with fifty. Without the lock it rose to about 2,370 at twenty clients and stayed there.

## Method

[`scripts/latency/measure.py`](../../scripts/latency/measure.py) runs everything and writes [one JSON file with every run](evidence/transfer-latency.json).

- **Isolation.** Every run gets a new `postgres:18` container and a new JVM. `fsync` and `synchronous_commit` are on and the data is on the laptop's NVMe disk. The runner checks this each time.
- **Load.** [k6](../../scripts/latency/transfers.js) runs from its Docker image on the host network with keep-alive. Each client sends one transfer after another between its own two INR wallets, each with a new key and reference. Any response other than 201 fails the run.
- **Timing.** Warm-up is 30 s and the measured window 60 s (15 s and 30 s in part C). A request counts when it starts inside the window. Latency is k6's `http_req_duration`.
- **Checks.** After every run, each wallet balance and the number of ledger entries must match the successful transfers. After every baseline run, reconciliation must be `ok`.
- **Wait sampler.** One open `psql` session reads `pg_stat_activity` every 20 ms during the measured window only. It puts each of the application's sessions in exactly one class.
- **Telling commits apart.** The claim and the posting both end in a plain `COMMIT`. The sampler first reads which sessions have a lock on the `chain_head` table, which only a posting does.

The classes needed one addition to the planned list: a session running the head-lock statement without waiting. A sample cannot show whether it already has the lock, so it is reported separately and counted neither as waiting nor as holding.

### The version without the head lock

[`no-head-lock.patch`](evidence/no-head-lock.patch) is **measurement only and must never be merged**. It breaks the hash chain on purpose. The runner applies it to a scratch copy outside the repository. It differs from the original in these ways:

| Step | Original | Without the head lock |
|---|---|---|
| `lockHead` | `SELECT last_seq, last_hash ... FOR UPDATE` | One `SELECT` of the same row with no row lock; the sequence number comes from `nextval` |
| Previous hash | The last entry's hash | Always the 32 zero bytes of the genesis head; the HMAC is still computed for each entry |
| Stored `prev_hash` | The previous hash | 32 random bytes, because the column is `UNIQUE` |
| `advanceHead` | One `UPDATE` of `chain_head` with a join | Nothing, so one statement and one round trip fewer |
| Schema | V1 and V2 | Adds V3, which creates the sequence and grants its use |

Reconciliation is skipped for this version. Balances and entry counts are still checked.

## Environment

| Item | Value |
|---|---|
| CPU | Intel Core Ultra 7 258V, 8 cores, 8 threads |
| RAM | 30.4 GiB |
| Disk and filesystem | SK hynix HFS512GEM4X169N NVMe SSD, ext4 |
| OS and kernel | Ubuntu 26.04.1 LTS, 7.0.0-48-generic |
| Power | On AC for every run; `balanced` profile, `powersave` governor |
| Docker, PostgreSQL | 29.9.1, 18.7 (`wal_sync_method` = `fdatasync`, `shared_buffers` = 128 MB, `max_wal_size` = 1 GB) |
| Java, k6 | OpenJDK 21.0.13.1, k6 2.4.0 |
| Hikari pool | 10 connections (the default; the application does not set it) |
| Source | `460b178` |
| One 8 kB `fdatasync` on this disk | 0.20 ms (`pg_test_fsync`) |
| One `SELECT 1` round trip | 0.033 ms through the published port, 0.011 ms directly to the container (`pgbench`) |

The run was on 25 December 2026 (IST) and took 41 minutes. Suspend was blocked with `systemd-inhibit`. All 31 planned runs succeeded and none was repeated. The JSON file holds image digests, file hashes, and the load average, temperature and power state around each run.

## Results

### A. Old method, unchanged

`scripts/verify_stage3.py --suite load`: a cold JVM and a Python client. NFR-1 is 10 clients with 100 transfers each. NFR-2 is 100 clients on one wallet. Both workloads passed in every run.

| Run | NFR-1 p95 (ms) | NFR-1 max (ms) | NFR-2 p95 (ms) | NFR-2 max (ms) | Load average before |
|---:|---:|---:|---:|---:|---:|
| 1 | 54.6 | 94.7 | 236.4 | 244.0 | 0.7 |
| 2 | 53.1 | 124.9 | 256.4 | 264.2 | 1.0 |
| 3 | 52.7 | 104.2 | 260.6 | 271.2 | 1.0 |
| 4 | 55.8 | 99.4 | 289.6 | 305.4 | 1.0 |
| 5 | 51.6 | 106.5 | 269.4 | 275.5 | 1.1 |
| **Median** | **53.1** | **104.2** | **260.6** | **271.2** | |

### B. Ten clients, with and without the head lock

The runs alternated: baseline, no head lock, baseline, and so on.

| Version | Run | Requests/s | Mean (ms) | p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | Load average before | CPU °C before |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Baseline | 1 | 350 | 28.33 | 26.89 | 60.91 | 74.49 | 111.23 | 1.1 | 45 |
| Baseline | 2 | 351 | 28.28 | 26.91 | 61.94 | 75.41 | 137.34 | 6.4 | 51 |
| Baseline | 3 | 349 | 28.40 | 27.34 | 61.60 | 75.83 | 104.90 | 6.1 | 51 |
| Baseline | 4 | 348 | 28.52 | 27.24 | 61.65 | 77.10 | 149.45 | 6.8 | 53 |
| Baseline | 5 | 366 | 27.10 | 24.39 | 59.28 | 71.91 | 113.86 | 5.8 | 52 |
| **Baseline** | **Median** | **350** | **28.33** | **26.91** | **61.60** | **75.41** | **113.86** | | |
| No head lock | 1 | 1976 | 4.96 | 4.18 | 8.67 | 10.87 | 115.26 | 2.0 | 45 |
| No head lock | 2 | 1825 | 5.38 | 4.35 | 9.06 | 11.17 | 97.19 | 2.6 | 44 |
| No head lock | 3 | 1948 | 5.04 | 4.21 | 8.73 | 10.86 | 131.70 | 2.8 | 44 |
| No head lock | 4 | 1870 | 5.25 | 4.26 | 8.99 | 11.13 | 120.82 | 3.0 | 45 |
| No head lock | 5 | 1603 | 6.12 | 5.63 | 9.45 | 13.67 | 87.52 | 3.2 | 48 |
| **No head lock** | **Median** | **1870** | **5.25** | **4.26** | **8.99** | **11.13** | **115.26** | | |

### C. One to fifty clients, one run each

| Clients | Version | Requests/s | Mean (ms) | p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | Load average before | CPU °C before |
|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|
| 1 | Baseline | 155 | 6.22 | 5.95 | 10.76 | 12.56 | 30.24 | 9.7 | 56 |
| 1 | No head lock | 181 | 5.29 | 5.21 | 8.12 | 9.25 | 32.48 | 4.2 | 46 |
| 2 | Baseline | 453 | 4.27 | 3.90 | 6.90 | 8.39 | 46.47 | 2.3 | 46 |
| 2 | No head lock | 551 | 3.49 | 3.23 | 5.65 | 6.75 | 46.72 | 2.1 | 47 |
| 5 | Baseline | 382 | 12.90 | 11.95 | 24.08 | 32.95 | 60.27 | 3.3 | 47 |
| 5 | No head lock | 1463 | 3.31 | 3.15 | 4.64 | 5.80 | 68.36 | 2.7 | 48 |
| 10 | Baseline | 394 | 25.21 | 20.53 | 58.56 | 71.77 | 101.35 | 3.6 | 50 |
| 10 | No head lock | 2232 | 4.38 | 4.20 | 5.78 | 8.42 | 65.11 | 2.8 | 47 |
| 20 | Baseline | 345 | 57.78 | 56.65 | 98.76 | 121.98 | 190.13 | 6.7 | 72 |
| 20 | No head lock | 2373 | 8.33 | 7.69 | 13.82 | 18.80 | 109.69 | 3.9 | 46 |
| 50 | Baseline | 337 | 147.91 | 140.22 | 283.11 | 363.14 | 604.70 | 8.4 | 56 |
| 50 | No head lock | 2371 | 20.98 | 19.59 | 44.16 | 60.97 | 144.30 | 4.5 | 46 |

### D. The sampler's own cost

Baseline, ten clients.

| Sampler | Run | Requests/s | Mean (ms) | p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | Load average before |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| On | 1 | 347 | 28.57 | 27.80 | 61.38 | 74.66 | 110.37 | 8.2 |
| On | 2 | 350 | 28.34 | 25.84 | 62.66 | 77.04 | 151.82 | 2.2 |
| **On** | **Mean** | **349** | **28.45** | **26.82** | **62.02** | **75.85** | **131.10** |  |
| Off | 1 | 351 | 28.25 | 26.68 | 61.50 | 75.09 | 108.30 | 2.9 |
| Off | 2 | 346 | 28.68 | 27.62 | 61.55 | 75.15 | 104.73 | 2.0 |
| **Off** | **Mean** | **349** | **28.47** | **27.15** | **61.53** | **75.12** | **106.51** |  |

The means with and without the sampler differ by less than the runs differ from each other, so no cost was detected.

## Share of request time spent waiting for the head lock

    requests in flight = requests/s × mean latency
    share              = average head-lock waiters / requests in flight

For the first run: 350.3 × 0.028332 s = 9.924 requests in flight, and 8.067 / 9.924 = 81.3%. The wait and hold columns divide the average number of sessions by requests/s.

| Run (part B) | Average head-lock waiters | Requests/s | Mean (ms) | Requests in flight | Share | Head-lock wait per request (ms) | Head-lock hold per request (ms) |
|---:|---:|---:|---:|---:|---:|---:|---:|
| 1 | 8.067 | 350.3 | 28.332 | 9.924 | 81.3% | 23.03 | 2.80 |
| 2 | 8.052 | 350.9 | 28.281 | 9.923 | 81.1% | 22.95 | 2.79 |
| 3 | 8.060 | 349.4 | 28.404 | 9.923 | 81.2% | 23.07 | 2.82 |
| 4 | 8.062 | 348.0 | 28.518 | 9.924 | 81.2% | 23.17 | 2.82 |
| 5 | 8.073 | 366.2 | 27.103 | 9.924 | 81.3% | 22.05 | 2.68 |
| **Median** | **8.062** | **350.3** | **28.332** | **9.924** | **81.2%** | **23.03** | **2.80** |

By number of clients (baseline, part C, one run each):

| Clients | Average head-lock waiters | Requests in flight | Share | Wait per request (ms) | Hold per request (ms) | In flight without an active database session | As a share of in flight |
|---:|---:|---:|---:|---:|---:|---:|---:|
| 1 | 0.00 | 0.96 | 0.0% | 0.00 | 2.85 | 0.27 | 27.8% |
| 2 | 0.17 | 1.93 | 8.9% | 0.38 | 2.03 | 0.34 | 17.7% |
| 5 | 3.07 | 4.93 | 62.4% | 8.05 | 2.58 | 0.37 | 7.5% |
| 10 | 8.05 | 9.92 | 81.2% | 20.46 | 2.49 | 0.35 | 3.5% |
| 20 | 8.30 | 19.92 | 41.6% | 24.07 | 2.85 | 10.10 | 50.7% |
| 50 | 8.26 | 49.89 | 16.5% | 24.48 | 2.91 | 40.10 | 80.4% |

**The share at twenty and fifty clients counts only waits inside PostgreSQL.** The application has ten connections, so at most nine sessions can wait behind the holder. The other requests are in the application, where the sampler cannot see them; the last two columns count them. They include requests queued for a connection as well as HTTP and JSON work.

## What the sessions were doing

Average sessions per class at ten clients (part B). Every sample added up to the ten sessions of the pool.

| Class | Run 1 | Run 2 | Run 3 | Run 4 | Run 5 | Baseline median | No-head-lock median |
|---|---:|---:|---:|---:|---:|---:|---:|
| Waiting for the head lock | 8.067 | 8.052 | 8.060 | 8.062 | 8.073 | 8.062 | 0.000 |
| Waiting for another lock | 0.000 | 0.000 | 0.000 | 0.000 | 0.000 | 0.000 | 0.000 |
| Running the head-lock statement, not waiting | 0.120 | 0.112 | 0.111 | 0.111 | 0.119 | 0.112 | 0.176 |
| Holding: idle in transaction | 0.507 | 0.497 | 0.503 | 0.508 | 0.493 | 0.503 | 2.469 |
| Holding: commit or WAL | 0.108 | 0.100 | 0.103 | 0.100 | 0.123 | 0.103 | 1.745 |
| Holding: other wait | 0.073 | 0.071 | 0.072 | 0.074 | 0.076 | 0.073 | 0.227 |
| Holding: running | 0.292 | 0.312 | 0.307 | 0.301 | 0.289 | 0.301 | 0.828 |
| Claim or other work | 0.414 | 0.431 | 0.410 | 0.435 | 0.410 | 0.414 | 2.920 |
| Idle | 0.419 | 0.424 | 0.435 | 0.410 | 0.418 | 0.419 | 1.625 |

Without the head lock, the "holding" rows mean only that a session was in the same part of a posting. It holds nothing that other clients wait for.

### What the lock holder spends its time on

| While holding the head lock | Run 1 | Run 2 | Run 3 | Run 4 | Run 5 | Median share | Per transfer (ms) |
|---|---:|---:|---:|---:|---:|---:|---:|
| Idle in transaction | 51.8% | 50.7% | 51.1% | 51.7% | 50.2% | 51.1% | 1.44 |
| Commit or WAL | 11.0% | 10.2% | 10.5% | 10.1% | 12.6% | 10.5% | 0.30 |
| Other wait | 7.5% | 7.3% | 7.3% | 7.5% | 7.7% | 7.5% | 0.21 |
| Running | 29.8% | 31.8% | 31.1% | 30.7% | 29.4% | 30.7% | 0.86 |

- **Idle in transaction** is time between statements: Java work, the driver, and the network path through Docker's port proxy. After taking the lock, a transfer sends 12 more statements and then `COMMIT`, so there are 13 such gaps. They average about 0.11 ms each.
- **Commit or WAL** is mostly `IO:WalSync`.
- **Other wait** is almost entirely `Client:ClientRead` on a session still marked active. That is also time waiting for the application's next message, so the application's side is close to 59% in total.
- **Running** is about 60% the three `INSERT` statements.

Milliseconds per transfer by statement, over all five baseline runs:

| Statement (times per transfer) | Running | Idle after it |
|---|---:|---:|
| Lock chain head (1) | not counted | 0.18 |
| Find reference (1) | 0.04 | 0.15 |
| Insert transaction (1) | 0.20 | 0.13 |
| Read transaction currency (1) | 0.02 | 0.09 |
| Read entry account (2) | 0.05 | 0.24 |
| Insert ledger entry (2) | 0.31 | 0.18 |
| Update balance (2) | 0.06 | 0.17 |
| Advance chain head (1) | 0.07 | 0.08 |
| Read posted transfer (1) | 0.03 | 0.12 |
| Complete key (1) | 0.08 | 0.07 |

## A shorter head lock

A second measurement compared the baseline with a prototype that holds the chain-head lock more briefly. The hash format, the synchronous chain and the schema are the same. The prototype exists only as [`short-lock-prototype.patch`](evidence/short-lock-prototype.patch); `src/` is unchanged. [Every run is in one JSON file](evidence/short-lock-latency.json).

At ten clients, medians of five alternating runs:

- **The hold fell from 2.26 ms to 0.92 ms per transfer.** Throughput went from 434 to 1,062 requests/s, the mean from 22.9 ms to 9.3 ms and p95 from 55.3 ms to 21.8 ms.
- **The head lock was still where most of the time went.** 69.2% of request time was spent waiting for it (baseline 81.4%), and some transfer held it in 97% of samples.
- **The commit became almost as large a part of the hold as the gaps between statements.** Commit or WAL was 34.1% of the hold and idle in transaction 36.0%. The commit itself did not get shorter: 0.31 ms against 0.27 ms.
- **From five clients up, throughput was flat** at 1,173 to 1,192 requests/s. The baseline fell from 398 at two clients to 331 at fifty.

### Order of the prototype

1. Set the timeouts and lock the accounts in ascending ID order, as today.
2. Look up the reference and check the business rules. A rejection or a reference replay stops here and never takes the head lock.
3. Insert the `transactions` row with `ON CONFLICT (reference_id) DO NOTHING`. If no row went in, look the reference up again and answer with the replay or `REFERENCE_ID_REUSED`.
4. Update both balances and render the response from values in memory.
5. Lock the chain head, insert both entries in one statement, advance the head, complete the key, commit.

The baseline sends 12 statements and `COMMIT` after taking the lock. The prototype sends 3 and `COMMIT`. **The order is not the only difference:** a transfer also sends 5 fewer statements in total, because the currency, both account types and the response come from memory (4 queries) and the two entry inserts became one.

### Method

The runner, load, sampler and checks are those described above, with these differences:

- **Part E** is 10 clients, 5 runs of each version, alternating (30 s warm-up, 60 s measured). **Part F** is 1 to 50 clients, one run each (15 s and 30 s).
- Balances, entry counts and reconciliation were checked after every run of both versions. All were `ok`.
- For the prototype, the reference lookup, the `transactions` insert and the balance updates count as "claim or other work", because they run before the lock.

The run was on 26 December 2026 (IST), on the same laptop and software versions as above, on AC power in the `balanced` profile, from source `d72ee73`. It took 32 minutes. All 22 planned runs succeeded and none was repeated. A desktop chat application and a browser were open when it started; the chat application was using about 40% of one core.

### E. Ten clients, baseline and short lock

| Version | Run | Requests/s | Mean (ms) | p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | Load average before | CPU °C before |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Baseline | 1 | 414 | 23.98 | 14.68 | 60.35 | 75.97 | 113.24 | 1.5 | 45 |
| Baseline | 2 | 497 | 19.98 | 11.20 | 51.98 | 67.91 | 146.36 | 3.6 | 50 |
| Baseline | 3 | 434 | 22.90 | 16.84 | 55.27 | 69.80 | 102.92 | 3.7 | 53 |
| Baseline | 4 | 479 | 20.74 | 14.33 | 51.05 | 66.01 | 126.74 | 4.5 | 53 |
| Baseline | 5 | 402 | 24.70 | 15.38 | 61.39 | 76.65 | 127.51 | 3.0 | 55 |
| **Baseline** | **Median** | **434** | **22.90** | **14.68** | **55.27** | **69.80** | **126.74** |  |  |
| Short lock | 1 | 1059 | 9.34 | 6.24 | 22.17 | 29.85 | 78.95 | 2.4 | 47 |
| Short lock | 2 | 1072 | 9.23 | 6.17 | 21.78 | 28.74 | 83.78 | 2.6 | 48 |
| Short lock | 3 | 1027 | 9.63 | 6.53 | 22.82 | 30.30 | 86.18 | 3.1 | 49 |
| Short lock | 4 | 1127 | 8.78 | 5.69 | 20.33 | 29.71 | 117.22 | 2.7 | 48 |
| Short lock | 5 | 1062 | 9.32 | 6.03 | 21.61 | 35.52 | 202.43 | 2.3 | 44 |
| **Short lock** | **Median** | **1062** | **9.32** | **6.17** | **21.78** | **29.85** | **86.18** |  |  |

### F. One to fifty clients, one run each

| Clients | Version | Requests/s | Mean (ms) | p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | Load average before | CPU °C before |
|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|
| 1 | Baseline | 184 | 5.24 | 4.99 | 9.12 | 11.49 | 36.40 | 3.5 | 47 |
| 1 | Short lock | 284 | 3.37 | 2.84 | 6.43 | 7.82 | 28.93 | 2.3 | 43 |
| 2 | Baseline | 398 | 4.85 | 4.81 | 7.33 | 8.48 | 43.50 | 2.1 | 49 |
| 2 | Short lock | 510 | 3.76 | 3.54 | 6.07 | 7.34 | 44.85 | 2.7 | 43 |
| 5 | Baseline | 362 | 13.62 | 12.76 | 25.27 | 34.88 | 66.85 | 2.2 | 44 |
| 5 | Short lock | 1191 | 4.11 | 3.98 | 5.86 | 7.67 | 65.15 | 2.4 | 44 |
| 10 | Baseline | 360 | 27.53 | 24.09 | 60.67 | 77.29 | 115.04 | 2.4 | 48 |
| 10 | Short lock | 1192 | 8.30 | 5.46 | 19.47 | 25.20 | 131.16 | 2.3 | 44 |
| 20 | Baseline | 345 | 57.79 | 57.04 | 98.34 | 118.64 | 173.76 | 2.8 | 49 |
| 20 | Short lock | 1178 | 16.88 | 14.84 | 32.67 | 42.06 | 111.68 | 2.1 | 44 |
| 50 | Baseline | 331 | 150.67 | 142.80 | 285.28 | 366.19 | 808.21 | 2.8 | 50 |
| 50 | Short lock | 1173 | 42.51 | 37.94 | 81.98 | 108.45 | 202.50 | 2.3 | 44 |

### Share of request time spent waiting for the head lock

| Version | Run (part E) | Average head-lock waiters | Requests/s | Mean (ms) | Requests in flight | Share | Head-lock wait per request (ms) | Head-lock hold per request (ms) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Baseline | 1 | 8.078 | 414.0 | 23.979 | 9.927 | 81.4% | 19.51 | 2.39 |
| Baseline | 2 | 8.072 | 496.9 | 19.983 | 9.928 | 81.3% | 16.25 | 1.99 |
| Baseline | 3 | 8.076 | 433.6 | 22.897 | 9.927 | 81.4% | 18.63 | 2.26 |
| Baseline | 4 | 8.074 | 478.9 | 20.735 | 9.931 | 81.3% | 16.86 | 2.06 |
| Baseline | 5 | 8.080 | 401.8 | 24.699 | 9.925 | 81.4% | 20.11 | 2.45 |
| **Baseline** | **Median** | **8.076** | **433.6** | **22.897** | **9.927** | **81.4%** | **18.63** | **2.26** |
| Short lock | 1 | 6.843 | 1058.6 | 9.340 | 9.888 | 69.2% | 6.46 | 0.92 |
| Short lock | 2 | 6.805 | 1071.7 | 9.226 | 9.887 | 68.8% | 6.35 | 0.90 |
| Short lock | 3 | 6.806 | 1027.2 | 9.625 | 9.887 | 68.8% | 6.63 | 0.95 |
| Short lock | 4 | 6.854 | 1126.8 | 8.777 | 9.890 | 69.3% | 6.08 | 0.86 |
| Short lock | 5 | 6.860 | 1062.0 | 9.315 | 9.893 | 69.3% | 6.46 | 0.92 |
| **Short lock** | **Median** | **6.843** | **1062.0** | **9.315** | **9.888** | **69.2%** | **6.46** | **0.92** |

By number of clients (part F, one run each). As above, at twenty and fifty clients the share counts only waits inside PostgreSQL.

| Clients | Version | Average head-lock waiters | Requests in flight | Share | Wait per request (ms) | Hold per request (ms) | In flight without an active database session | As a share of in flight |
|---:|---|---:|---:|---:|---:|---:|---:|---:|
| 1 | Baseline | 0.00 | 0.96 | 0.0% | 0.00 | 2.39 | 0.26 | 27.5% |
| 1 | Short lock | 0.00 | 0.96 | 0.0% | 0.00 | 0.84 | 0.27 | 28.8% |
| 2 | Baseline | 0.20 | 1.93 | 10.2% | 0.50 | 2.32 | 0.36 | 18.4% |
| 2 | Short lock | 0.07 | 1.92 | 3.6% | 0.14 | 1.00 | 0.43 | 22.3% |
| 5 | Baseline | 3.09 | 4.92 | 62.7% | 8.53 | 2.72 | 0.36 | 7.4% |
| 5 | Short lock | 1.91 | 4.89 | 39.1% | 1.60 | 0.82 | 0.57 | 11.7% |
| 10 | Baseline | 8.06 | 9.92 | 81.2% | 22.36 | 2.73 | 0.34 | 3.5% |
| 10 | Short lock | 6.86 | 9.89 | 69.4% | 5.76 | 0.82 | 0.59 | 5.9% |
| 20 | Baseline | 8.29 | 19.93 | 41.6% | 24.03 | 2.84 | 10.13 | 50.9% |
| 20 | Short lock | 7.22 | 19.88 | 36.3% | 6.13 | 0.83 | 10.22 | 51.4% |
| 50 | Baseline | 8.28 | 49.92 | 16.6% | 24.98 | 2.96 | 40.11 | 80.3% |
| 50 | Short lock | 7.23 | 49.88 | 14.5% | 6.16 | 0.83 | 40.24 | 80.7% |

### What the sessions and the lock holder were doing

Average sessions per class at ten clients, median of five runs:

| Class | Baseline | Short lock |
|---|---:|---:|
| Waiting for the head lock | 8.076 | 6.843 |
| Waiting for another lock | 0.000 | 0.000 |
| Running the head-lock statement, not waiting | 0.109 | 0.191 |
| Holding: idle in transaction | 0.484 | 0.349 |
| Holding: commit or WAL | 0.124 | 0.331 |
| Holding: other wait | 0.071 | 0.032 |
| Holding: running | 0.303 | 0.255 |
| Claim or other work | 0.422 | 1.315 |
| Idle | 0.405 | 0.679 |

What the holder spends its time on:

| Version | While holding the head lock | Run 1 | Run 2 | Run 3 | Run 4 | Run 5 | Median share | Per transfer (ms) |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| Baseline | Idle in transaction | 48.7% | 49.1% | 49.3% | 48.8% | 50.0% | 49.1% | 1.12 |
| Baseline | Commit or WAL | 11.5% | 12.9% | 12.6% | 13.3% | 12.5% | 12.6% | 0.27 |
| Baseline | Other wait | 7.2% | 7.2% | 7.3% | 7.2% | 6.9% | 7.2% | 0.17 |
| Baseline | Running | 32.6% | 30.8% | 30.8% | 30.7% | 30.6% | 30.8% | 0.70 |
| Short lock | Idle in transaction | 36.0% | 38.0% | 37.9% | 34.6% | 35.7% | 36.0% | 0.33 |
| Short lock | Commit or WAL | 34.1% | 32.6% | 33.3% | 35.6% | 34.9% | 34.1% | 0.31 |
| Short lock | Other wait | 3.6% | 3.0% | 3.3% | 4.0% | 3.2% | 3.3% | 0.03 |
| Short lock | Running | 26.3% | 26.4% | 25.5% | 25.8% | 26.2% | 26.2% | 0.24 |

Milliseconds per transfer by statement while holding the lock, over all five runs of each version:

| Statement | Baseline: times | Running | Idle after it | Short lock: times | Running | Idle after it |
|---|---:|---:|---:|---:|---:|---:|
| Lock chain head | 1 | not counted | 0.15 | 1 | not counted | 0.13 |
| Find reference | 1 | 0.03 | 0.12 | before the lock |  |  |
| Insert transaction | 1 | 0.16 | 0.10 | before the lock |  |  |
| Read transaction currency | 1 | 0.01 | 0.06 | not sent |  |  |
| Read entry account | 2 | 0.04 | 0.18 | not sent |  |  |
| Insert ledger entries | 2 | 0.24 | 0.14 | 1 | 0.14 | 0.08 |
| Update balance | 2 | 0.06 | 0.12 | before the lock |  |  |
| Advance chain head | 1 | 0.06 | 0.06 | 1 | 0.05 | 0.07 |
| Read posted transfer | 1 | 0.02 | 0.09 | not sent |  |  |
| Complete key | 1 | 0.07 | 0.06 | 1 | 0.05 | 0.05 |

### Lock analysis

Every lock and possible wait, in the order the prototype takes them:

| Operation | 1 | 2 | 3 | 4 |
|---|---|---|---|---|
| Deposit | Funding account and wallet, ascending ID | `reference_id` unique index | Chain head | Own key row |
| Transfer | Both wallets, ascending ID | `reference_id` unique index | Chain head | Own key row |
| Reversal | Both wallets, ascending ID | Shared key lock on the original transfer (never waits) | Chain head | None: a reversal has no key |
| Claim, takeover, release | One key row | | | |
| Expiry job | Expired key rows only | | | |

**No cycle is possible.**

- **The deadlock in [ADR-003](../adr/ADR-003-idempotency.md) section 6** needs a head holder that waits for a `reference_id`. Here each posting inserts its only reference before it asks for the head, so the holder never does.
- **The head holder** touches only its own rows, and indexes that only a head holder writes to. The one thing it can wait for is its own key row, as today. A takeover, release or expiry that has that row never waits for the head.
- **Accounts** are taken before everything else in ascending order, so postings that wait for accounts hold nothing that a later step needs.
- **Two reversals of one transfer** are serialised by the wallet locks, so the already-reversed check is safe without the head lock.
- **Two postings with one reference:** if they share an account, the account lock serialises them. If not, the second waits at `ON CONFLICT` until the first commits or rolls back, within the posting's 2 s lock timeout.

A 20-second stress run with 16 clients (deposits, transfers, raced reversals, shared references and forced takeovers) ended with 0 deadlocks, no 5xx, no PostgreSQL errors and reconciliation `ok` for the baseline, the prototype and the rejected order below. This supports the analysis but does not prove it.

This order departs from ADR-003 section 6, which puts the reference lookup and the `transactions` insert after the head lock.

### Rejected order: completing the key before the head lock

The first design completed the key before taking the head lock, so that one statement fewer ran under it. **It breaks the immediate 409 of FR-2.8.** The uncommitted key update stays open while the posting queues for the head. A duplicate's claim is an `INSERT ... ON CONFLICT DO NOTHING` on the same key, and PostgreSQL makes it wait until that update commits.

The probe held the chain head for 1.5 s from another session. It sent one transfer, then nine duplicates with the same key and one unrelated wallet read ([evidence](evidence/short-lock-order-probe.json), which also holds the stress results):

| Version | The nine duplicates got | Slowest duplicate (ms) | Unrelated read (ms) |
|---|---|---:|---:|
| Baseline | 9 × 409 | 44 | 9 |
| Key completed before the head lock (rejected) | 9 × 201 replay, after waiting | 1,034 | 924 |
| Key completed last (the prototype) | 9 × 409 | 35 | 7 |

The unrelated read was slow because the waiting duplicates used up the ten connections. No money was posted twice. The rejected order was not measured for latency and its patch is not kept.

### Tests

Run on scratch copies; no test was edited.

| Version | `./mvnw verify` | 2,000 random sequences | 200 concurrent batches |
|---|---|---|---|
| Baseline | 278 of 278 pass | not run | not run |
| Key completed before the head lock (rejected) | 3 of 278 fail | 0 violations | 0 violations |
| Key completed last (the prototype) | 278 of 278 pass | 0 violations (2 × 1,000) | 0 violations |

The three failures of the rejected order:

- `concurrentSameKeyRequestReturns409WithoutChangingTheClaim` checks a guarantee, FR-2.8, and the guarantee was broken.
- `aClaimLostOnceIsReclaimedAndPostsExactlyOnce` and `aClaimLostOnEveryAttemptEndsIn503WithNothingCommitted` failed only because of the changed order. They delete the claim after the head lock, when the posting had already locked that row.

The property tests did not catch the 409 problem, because they accept either a 409 or a replay for a concurrent duplicate.

### Limits of this comparison

The [limits](#limits) below apply here too. In addition:

- **The two days differ.** The baseline median at ten clients was 434 requests/s here and 350 on 25 December, and its five runs spread more (402 to 497, against 348 to 366). The cause was not measured. Compare versions within one day's alternating runs, not across days; the version without the head lock was not run again.
- **Transfers only.** Each client had its own wallet pair, so deposits, reversals and several clients sharing a wallet were not timed.
- **Two holders in one sample.** 3 of 48,000 samples (1 baseline, 2 short lock) showed two sessions as holders. Only one transaction can hold the row lock; the sampler reads the sessions one after another, so a hand-over during a reading can look like this.
- **One slow request.** Run 5 of the short lock had a maximum of 202 ms, against 79 to 117 ms in the other four. The cause was not measured.

## Limits

- **One laptop.** k6, the API and PostgreSQL shared eight cores of two different kinds, in the `balanced` power profile.
- **Closed loop.** Each client waits for its response before sending again, so the results describe a fixed number of clients, not a fixed arrival rate.
- **Port proxy.** The API reaches PostgreSQL through Docker's published port. That added about 0.02 ms to each `SELECT 1` round trip, and it counts as idle in transaction here.
- **Connections.** k6 opened about one new connection per 100 requests, although keep-alive was on. Reconnecting is not part of `http_req_duration`.
- **Not only the lock.** The version without the lock also saves one `UPDATE` and one round trip, so the whole gain cannot be credited to the lock. At one client, where nobody waits, its mean was 5.29 ms against 6.22 ms, from one run each. In the other direction, commits took longer without the lock (0.90 ms against 0.30 ms per transfer at ten clients), mostly waiting for another session's WAL write.
- **Sampling.** PostgreSQL reads a session's state and its wait event at slightly different moments, so a few observations mix two. No baseline sample showed two holders at once.
- **Part C has one run per point.** One client was slower per request than two in both versions (6.22 ms against 4.27 ms in the baseline). The cause was not measured.
- **Window.** The baseline at ten clients reached 394 requests/s in part C (15 s warm-up, 30 s measured) and a median of 350 in part B (30 s and 60 s). The next day the difference went the other way (360 in part F, 434 in part E), so the length of the window alone does not explain it. The cause was not measured.
- **Run-to-run spread.** The fifth run without the head lock was slower than the other four (1,603 requests/s against 1,825 to 1,976). It is kept in the median.
- **Load average.** Runs started ten seconds after the previous one, so the load average before a run mostly shows the run before it.

## Reproduce

On Linux with Docker, Java 21, Python 3 and `systemd-inhibit`, on AC power and otherwise idle:

```bash
python3 scripts/latency/measure.py smoke --output /tmp/latency-smoke.json   # about 4 minutes, checks the method
python3 scripts/latency/measure.py full --output transfer-latency.json      # about 41 minutes
python3 scripts/latency/measure.py short-lock-smoke --output /tmp/short-lock-smoke.json   # checks the short-lock method
python3 scripts/latency/measure.py short-lock --output short-lock-latency.json            # about 32 minutes
```

The runner builds the versions it needs from the committed source in a temporary folder. It uses a local Docker engine only and removes the containers it created. A failed run stays in the JSON file with its reason and is never repeated.
