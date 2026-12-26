"""Measure where transfer latency comes from: k6 load, a PostgreSQL wait sampler and patched versions of the API.

Measurement only. The method and results are in docs/testing/latency-analysis.md.
"""

import argparse
import base64
from collections import Counter
from contextlib import contextmanager
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import secrets
import shutil
import signal
import statistics
import subprocess
import sys
from tempfile import TemporaryDirectory
import time
from uuid import uuid4

SCRIPT = Path(__file__).resolve()
REPO = SCRIPT.parents[2]
sys.path.insert(0, str(REPO / "scripts"))

from benchmark_reconciliation import (  # noqa: E402
    DATABASE, api, clean_java_env, command, database, java_runtime, psql, require_local_docker,
)
from verify_stage3 import Ledger, check  # noqa: E402

K6_IMAGE = "grafana/k6:2.4.0"
BASELINE, VARIANT, SHORT_LOCK = "baseline", "no-head-lock", "short-lock"
PATCHES = {
    VARIANT: REPO / "docs/testing/evidence/no-head-lock.patch",
    SHORT_LOCK: REPO / "docs/testing/evidence/short-lock-prototype.patch",
}
AMOUNT = 100
DEPOSIT = 100_000_000
K6_STARTUP_SECONDS = 5
SAMPLE_SECONDS = 0.02

# ---------------------------------------------------------------------------------------------------------------
# Wait classes
# ---------------------------------------------------------------------------------------------------------------

HEAD_WAIT = "waiting_head_lock"
OTHER_LOCK_WAIT = "waiting_other_lock"
HEAD_STATEMENT = "head_statement_not_waiting"
HOLD_APP = "holding_idle_in_transaction"
HOLD_COMMIT = "holding_commit_or_wal"
HOLD_OTHER_WAIT = "holding_other_wait"
HOLD_RUNNING = "holding_running"
OTHER_WORK = "claim_or_other_work"
IDLE = "idle"
HOLDING = (HOLD_APP, HOLD_COMMIT, HOLD_OTHER_WAIT, HOLD_RUNNING)
CLASSES = (HEAD_WAIT, OTHER_LOCK_WAIT, HEAD_STATEMENT, *HOLDING, OTHER_WORK, IDLE)

WAL_EVENTS = {"WalSync", "WalWrite", "WALWrite", "WalInitSync", "WalInitWrite"}
HEAD, AFTER_HEAD, BEFORE_HEAD, COMMIT = "head", "after head", "before head or claim", "commit"
# Every statement a transfer sends, by its first words. The head lock is held from the head statement to COMMIT.
STATEMENTS = (
    ("SELECT last_seq,last_hash FROM chain_head", HEAD, "lock chain head"),
    ("SELECT nextval('measurement_only_chain_seq')", HEAD, "sequence instead of head lock"),
    ("SELECT id, type, currency, reference_id, created_at, request_fingerprint", AFTER_HEAD, "find reference"),
    ("INSERT INTO transactions", AFTER_HEAD, "insert transaction"),
    ("SELECT currency FROM transactions", AFTER_HEAD, "read transaction currency"),
    ("SELECT a.account_type,a.currency FROM accounts", AFTER_HEAD, "read entry account"),
    ("INSERT INTO ledger_entries", AFTER_HEAD, "insert ledger entry"),
    ("UPDATE accounts SET stored_balance", AFTER_HEAD, "update balance"),
    ("UPDATE chain_head", AFTER_HEAD, "advance chain head"),
    ("SELECT t.id, t.type, t.reference_id", AFTER_HEAD, "read posted transfer"),
    ("UPDATE idempotency_keys SET status = 'completed'", AFTER_HEAD, "complete key"),
    ("COMMIT", COMMIT, "commit"),
    ("INSERT INTO idempotency_keys", BEFORE_HEAD, "claim key"),
    ("BEGIN", BEFORE_HEAD, "begin"),
    ("SHOW TRANSACTION ISOLATION LEVEL", BEFORE_HEAD, "read isolation level"),
    ("SET LOCAL", BEFORE_HEAD, "set timeouts"),
    ("SELECT id, account_type, currency, stored_balance FROM accounts", BEFORE_HEAD, "lock wallets"),
)
# The short-lock version sends these before it takes the head lock.
MOVED_BEFORE_HEAD = {SHORT_LOCK: {"find reference", "insert transaction", "update balance"}}


def statement(query, variant=BASELINE):
    """The phase and label of a statement from pg_stat_activity; the phase is None when it is not a transfer's."""
    text = " ".join(query.split())
    for prefix, phase, label in STATEMENTS:
        if text.startswith(prefix):
            return BEFORE_HEAD if label in MOVED_BEFORE_HEAD.get(variant, ()) else phase, label
    return None, "unrecognised: " + text[:80]


def classify(state, wait_type, wait_event, query, touched_head, variant=BASELINE):
    """The class of one application session.

    ``touched_head`` is whether the session's open transaction has a lock on the chain_head table. The claim and
    the posting both end in a plain COMMIT, so only this tells their commits apart.
    """
    if state == "idle":
        return IDLE
    phase, _ = statement(query, variant)
    if phase == HEAD and state == "active":
        return HEAD_WAIT if wait_type == "Lock" else HEAD_STATEMENT
    if phase in (HEAD, AFTER_HEAD) or phase == COMMIT and touched_head:
        if state != "active":
            return HOLD_APP
        if phase == COMMIT or wait_event in WAL_EVENTS:
            return HOLD_COMMIT
        return HOLD_OTHER_WAIT if wait_type else HOLD_RUNNING
    return OTHER_LOCK_WAIT if wait_type == "Lock" else OTHER_WORK


# ---------------------------------------------------------------------------------------------------------------
# Wait sampler
# ---------------------------------------------------------------------------------------------------------------

# One simple-query message, so one round trip and one transaction per sample. The table locks are read first: a
# session seen with a chain_head lock and then in COMMIT can only be committing the posting that took that lock.
SAMPLER_SETUP = r"""
PREPARE head AS SELECT 'L', pid FROM pg_locks
    WHERE locktype = 'relation' AND relation = 'public.chain_head'::regclass AND granted;
PREPARE sessions AS SELECT 'A', pid, state, wait_event_type, wait_event, translate(left(query, 200), E'\n\t', '  ')
    FROM pg_stat_activity WHERE usename = 'ledger_app' AND backend_type = 'client backend';
PREPARE total AS SELECT 'T', extract(epoch FROM clock_timestamp()), count(*)
    FROM pg_stat_activity WHERE usename = 'ledger_app';
"""
SAMPLE = "EXECUTE head\\; EXECUTE sessions\\; EXECUTE total;\n"


@contextmanager
def sampler(container, output):
    """One open psql session. Yields a function that samples from ``start`` to ``end`` while ``running()``."""
    with output.open("w", encoding="utf-8") as file:
        process = subprocess.Popen(
            ("docker", "exec", "-i", container, "psql", "-X", "-qAt", "-F", "\t", "-v", "ON_ERROR_STOP=1",
             "-U", "ledger", "-d", DATABASE),
            stdin=subprocess.PIPE, stdout=file, stderr=subprocess.STDOUT, text=True)

        def send(text):
            process.stdin.write(text)
            process.stdin.flush()

        def run(start, end, running):
            tick = start
            while tick < end and running():
                time.sleep(max(0, tick - time.time()))
                send(SAMPLE)
                tick = max(tick + SAMPLE_SECONDS, time.time())

        try:
            send(SAMPLER_SETUP)
            yield run
            process.stdin.close()
            check(process.wait(timeout=15) == 0, "The sampler session failed: " + output.read_text()[-500:])
        finally:
            if process.poll() is None:
                process.kill()
                process.wait()


def read_samples(lines, start, end, variant=BASELINE):
    """Averages over every sample taken between ``start`` and ``end``."""
    classes, detail, waiters_per_sample = Counter(), Counter(), Counter()
    times, sessions_seen, totals = [], [], []
    several_holders = misfits = head_mismatches = early_heads = 0
    head, sessions = set(), []
    for line in lines:
        kind, *fields = line.rstrip("\n").split("\t")
        if kind == "L":
            head.add(fields[0])
        elif kind == "A":
            sessions.append(fields)
        elif kind == "T":
            moment, total = float(fields[0]), int(fields[1])
            if start <= moment <= end:
                sample = Counter()
                for pid, state, wait_type, wait_event, query in sessions:
                    touched = pid in head
                    name = classify(state, wait_type, wait_event, query, touched, variant)
                    phase, label = statement(query, variant)
                    sample[name] += 1
                    if state != "idle":
                        misfits += phase is None
                        head_mismatches += phase == AFTER_HEAD and not touched
                        early_heads += phase == BEFORE_HEAD and touched
                        detail[name, label, state, wait_type, wait_event] += 1
                classes += sample
                waiters_per_sample[sample[HEAD_WAIT]] += 1
                several_holders += sum(sample[name] for name in HOLDING) > 1
                times.append(moment)
                sessions_seen.append(sum(sample.values()))
                totals.append(total)
            head, sessions = set(), []
        else:
            raise RuntimeError("Unexpected sampler output: " + line)
    count = len(times)
    check(count > 0, "The sampler returned no samples in the measured window")
    gaps = [(later - earlier) * 1000 for earlier, later in zip(times, times[1:])]
    return {
        "samples": count,
        "median_interval_ms": round(statistics.median(gaps), 3) if gaps else None,
        "longest_interval_ms": round(max(gaps), 3) if gaps else None,
        "average_sessions": {name: classes[name] / count for name in CLASSES},
        "average_sessions_total": statistics.fmean(totals),
        "max_sessions": max(totals),
        "samples_where_classes_do_not_add_up": sum(a != b for a, b in zip(sessions_seen, totals)),
        "unrecognised_statements": misfits,
        "after_head_without_head_table_lock": head_mismatches,
        "before_head_with_head_table_lock": early_heads,
        "samples_with_more_than_one_holder": several_holders,
        "samples_by_head_waiters": {str(key): waiters_per_sample[key] for key in sorted(waiters_per_sample)},
        "observations": [
            {"class": key[0], "statement": key[1], "state": key[2],
             "wait": f"{key[3]}:{key[4]}" if key[3] else None, "sessions": number}
            for key, number in detail.most_common()],
    }


# ---------------------------------------------------------------------------------------------------------------
# One run
# ---------------------------------------------------------------------------------------------------------------

def drive(base, pairs, container, directory, variant, warmup, measured, sampled):
    """Load the API with k6 and, when asked, sample the database during the measured window only."""
    start = time.time() + K6_STARTUP_SECONDS + warmup
    end = start + measured
    name = "ledger-latency-k6-" + uuid4().hex
    values = {"BASE_URL": base, "PAIRS": json.dumps(pairs), "AMOUNT": AMOUNT, "MEASURE_FROM": round(start * 1000),
              "MEASURE_UNTIL": round(end * 1000), "K6_NO_USAGE_REPORT": "true"}
    arguments = [part for key, value in values.items() for part in ("-e", f"{key}={value}")]
    k6 = subprocess.Popen(
        ("docker", "run", "--rm", "--name", name, "--network", "host", "-v", f"{SCRIPT.parent}:/scripts:ro",
         *arguments, K6_IMAGE, "run", "--quiet", "/scripts/transfers.js"),
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    samples = directory / "samples.tsv"
    try:
        if sampled:
            with sampler(container, samples) as sample:
                sample(start, end, lambda: k6.poll() is None)
        output, errors = k6.communicate(timeout=warmup + measured + 60)
    finally:
        if k6.poll() is None:
            subprocess.run(("docker", "rm", "-f", name), capture_output=True)
            k6.kill()
            k6.wait()
    check(k6.returncode == 0, f"k6 exited with code {k6.returncode}: {errors.strip()[-1000:]}")
    report = json.loads(output)
    check(start * 1000 - report["started"] >= warmup * 1000,
          "k6 started too late to warm up for the full time")
    waits = None
    if sampled:
        with samples.open(encoding="utf-8") as lines:
            waits = read_samples(lines, start, end, variant)
    return report, waits


def check_ledger(ledger, container, pairs, posted):
    for (sender, recipient), count in zip(pairs, posted):
        check([ledger.balance(sender), ledger.balance(recipient)] == [DEPOSIT - AMOUNT * count, AMOUNT * count],
              "A wallet pair does not match its successful transfers")
    entries = int(psql(container, "-c", "SELECT count(*) FROM ledger_entries"))
    check(entries == 2 * (len(pairs) + sum(posted)), "The ledger must have exactly two entries per posting")
    return entries


def head_lock_share(rate, mean_ms, waits):
    in_flight = rate * mean_ms / 1000
    waiting = waits["average_sessions"][HEAD_WAIT]
    holding = sum(waits["average_sessions"][name] for name in HOLDING)
    return {
        "average_head_lock_waiters": waiting,
        "average_requests_in_flight": in_flight,
        "share_of_request_time_waiting_for_head_lock": waiting / in_flight,
        # Little's law again: average sessions in a class / requests per second = time per request in that class.
        "head_lock_wait_ms_per_request": waiting / rate * 1000,
        "head_lock_hold_ms_per_request": holding / rate * 1000,
    }


def postgres_settings(container):
    names = ("server_version", "fsync", "synchronous_commit", "wal_sync_method", "full_page_writes",
             "shared_buffers", "max_wal_size", "checkpoint_timeout", "commit_delay", "max_connections")
    return {name: psql(container, "-c", f"SHOW {name}") for name in names}


def data_disk(container):
    """The filesystem under PostgreSQL's data, as the container sees it."""
    path = psql(container, "-c", "SHOW data_directory")
    device, kind = command("docker", "exec", container, "df", "--output=source,fstype", path).splitlines()[1].split()
    return {"device": device, "filesystem": kind}


def transfer_run(context, variant, clients, warmup, measured, sampled=True, deposit=DEPOSIT):
    admin, key = (base64.b64encode(secrets.token_bytes(32)).decode() for _ in range(2))
    db_password, app_password = secrets.token_hex(32), secrets.token_hex(32)
    environment = {"LEDGER_ADMIN_KEY": admin, "LEDGER_HMAC_KEY": key}
    with TemporaryDirectory(prefix="ledger-latency-") as temp, database(db_password) as (container, port):
        directory = Path(temp)
        store = directory / "checkpoints"
        store.mkdir()
        (store / "0000000000.anchor").write_bytes(f"0|null|{'0' * 64}|2026-01-01T00:00:00Z\n".encode("ascii"))
        with api(context["java"], context["jars"][variant], directory, port, db_password, environment,
                 app_password=app_password) as base:
            settings, disk = postgres_settings(container), data_disk(container)
            check(settings["fsync"] == settings["synchronous_commit"] == "on", "PostgreSQL must sync every commit")
            check(disk["filesystem"] not in ("tmpfs", "ramfs", "overlay"), f"The data is not on a real disk: {disk}")
            ledger = Ledger(base, admin)
            pairs = [(ledger.wallet(), ledger.wallet()) for _ in range(clients)]
            for sender, _ in pairs:
                ledger.deposit(sender, deposit)
            report, waits = drive(base, pairs, container, directory, variant, warmup, measured, sampled)
            entries = check_ledger(ledger, container, pairs, report["posted"])
            reconciliation = None
            if variant != VARIANT:
                reconciliation = ledger.reconciled()["status"]
    latency = report["latency"]
    rate = latency["count"] / measured
    result = {
        "measured_requests": latency["count"], "all_requests_with_warmup": sum(report["posted"]),
        "requests_per_second": rate, "mean_ms": latency["avg"], "p50_ms": latency["med"],
        "p95_ms": latency["p(95)"], "p99_ms": latency["p(99)"], "max_ms": latency["max"],
        "connections_opened": report["connections"], "ledger_entries": entries, "balances": "ok",
        "reconciliation": reconciliation or "skipped: this variant breaks the hash chain on purpose",
        "postgresql": settings, "data_disk": disk, "waits": waits,
    }
    if waits:
        result["head_lock"] = head_lock_share(rate, latency["avg"], waits)
    return result


def old_method_run(context):
    """The unchanged Stage 3 load suite. Exit code 1 with a report means a missed target, not a failed run."""
    done = subprocess.run(
        (sys.executable, str(REPO / "scripts/verify_stage3.py"), str(context["jars"][BASELINE]), "--suite", "load",
         "--java", context["java"]), capture_output=True, text=True)
    try:
        return {"exit_code": done.returncode, **json.loads(done.stdout)}
    except json.JSONDecodeError:
        raise RuntimeError(f"verify_stage3.py gave no report: {done.stderr.strip()[-1500:]}") from None


# ---------------------------------------------------------------------------------------------------------------
# Builds and environment
# ---------------------------------------------------------------------------------------------------------------

def build(directory, variants):
    """Package the committed source in scratch copies: as it is, and once with each patch."""
    check(not command("git", "status", "--porcelain", "src", "pom.xml", cwd=REPO), "src/ and pom.xml must be clean")
    archive = subprocess.run(("git", "archive", "HEAD", "pom.xml", "mvnw", ".mvn", "config", "src"), cwd=REPO,
                             check=True, stdout=subprocess.PIPE).stdout
    jars = {}
    for variant in variants:
        source = directory / variant
        source.mkdir()
        subprocess.run(("tar", "-x", "-C", str(source)), input=archive, check=True)
        if variant in PATCHES:
            subprocess.run(("git", "apply", str(PATCHES[variant])), cwd=source, check=True)
        done = subprocess.run(("./mvnw", "-B", "-q", "-DskipTests", "package"), cwd=source,
                              env=clean_java_env(), capture_output=True, text=True)
        check(done.returncode == 0, f"The {variant} build failed: {done.stdout[-2000:]}")
        jar, = source.glob("target/financial-ledger-api-*.jar")
        jars[variant] = shutil.copy(jar, directory / f"{variant}.jar")
    return jars


def read(path):
    try:
        return Path(path).read_text().strip()
    except OSError:
        return None


def machine_state():
    power = Path("/sys/class/power_supply")
    mains = [read(supply / "online") for supply in power.glob("*") if read(supply / "type") == "Mains"]
    package = [int(read(zone / "temp")) / 1000 for zone in Path("/sys/class/thermal").glob("thermal_zone*")
               if read(zone / "type") == "x86_pkg_temp"]
    return {"time": datetime.now(timezone.utc).isoformat(timespec="seconds"), "load_average": os.getloadavg(),
            "on_ac_power": "1" in mains if mains else None, "power_profile": power_profile(),
            "cpu_package_celsius": package[0] if package else None}


def power_profile():
    if shutil.which("powerprofilesctl"):
        return command("powerprofilesctl", "get")
    return read("/sys/firmware/acpi/platform_profile")


def probes():
    """Two costs that every run includes: a WAL flush on this disk and a round trip through Docker's port proxy."""
    with database(secrets.token_hex(32)) as (container, port):
        flush = command("docker", "exec", container, "pg_test_fsync", "-s", "1", "-f",
                        "/var/lib/postgresql/fsync-probe", stderr=subprocess.STDOUT)
        psql(container, "-c", "CREATE ROLE probe LOGIN PASSWORD 'local-probe-only'")
        address = command("docker", "inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}",
                          container)
        trips = {}
        for name, host, target in (("published_port", "127.0.0.1", port), ("container_address", address, "5432")):
            text = subprocess.run(
                ("docker", "run", "--rm", "-i", "--network", "host", "-e", "PGPASSWORD=local-probe-only",
                 "postgres:18", "pgbench", "-n", "-T", "3", "-c", "1", "-M", "prepared", "-f", "/dev/stdin",
                 "-h", host, "-p", target, "-U", "probe", DATABASE),
                input="SELECT 1;\n", check=True, capture_output=True, text=True).stdout
            trips[name + "_ms"] = float(re.search(r"latency average = ([\d.]+) ms", text)[1])
    first = re.search(r"^\s+fdatasync\s+[\d.]+ ops/sec\s+(\d+) usecs/op", flush, re.MULTILINE)
    return {"fdatasync_8kb_microseconds": int(first[1]), "select_1_round_trip": trips}


def environment(context):
    cpu = read("/proc/cpuinfo") or ""
    memory = re.search(r"MemTotal:\s+(\d+)", read("/proc/meminfo") or "")
    root = command("docker", "info", "--format", "{{.DockerRootDir}}")
    disk = command("lsblk", "-dn", "-o", "NAME,MODEL,TRAN,ROTA", "-e", "7")
    return {
        "cpu": re.search(r"model name\s*: (.+)", cpu)[1], "logical_cpus": os.cpu_count(),
        "memory_gib": round(int(memory[1]) / 1024 ** 2, 1), "disk": disk,
        "docker_root_filesystem": command("stat", "-f", "-c", "%T", str(Path(root).parent)),
        "os": platform.freedesktop_os_release()["PRETTY_NAME"], "kernel": platform.release(),
        "cpu_governor": read("/sys/devices/system/cpu/cpu0/cpufreq/scaling_governor"),
        "docker": context["docker"], "java": context["java_version"],
        "k6": command("docker", "run", "--rm", K6_IMAGE, "version"), "k6_image": image_digest(K6_IMAGE),
        "postgresql_image": image_digest("postgres:18"),
        "hikari_maximum_pool_size": "10 (HikariCP default; the application does not set it)",
        "git_revision": command("git", "rev-parse", "HEAD", cwd=REPO),
        "sha256": {Path(path).name: hashlib.sha256(Path(path).read_bytes()).hexdigest()
                   for path in (SCRIPT, SCRIPT.with_name("transfers.js"), *context["jars"].values(),
                                *(PATCHES[name] for name in context["jars"] if name in PATCHES))},
        "sample_interval_ms": SAMPLE_SECONDS * 1000, "probes": probes(), "at_start": machine_state(),
    }


def image_digest(image):
    return command("docker", "image", "inspect", "-f", "{{index .RepoDigests 0}}", image)


@contextmanager
def no_suspend():
    process = subprocess.Popen(("systemd-inhibit", "--what=sleep:idle", "--mode=block", "--who=ledger latency run",
                                "--why=Measuring transfer latency", "sleep", "infinity"))
    try:
        time.sleep(1)
        check(process.poll() is None, "systemd-inhibit did not take the lock")
        yield
    finally:
        process.terminate()
        process.wait()


# ---------------------------------------------------------------------------------------------------------------
# Plans
# ---------------------------------------------------------------------------------------------------------------

def full_plan():
    runs = [{"part": "A", "repeat": n} for n in range(1, 6)]
    runs += [{"part": "B", "repeat": n, "variant": variant, "clients": 10, "warmup": 30, "measured": 60}
             for n in range(1, 6) for variant in (BASELINE, VARIANT)]
    runs += [{"part": "C", "variant": variant, "clients": clients, "warmup": 15, "measured": 30}
             for clients in (1, 2, 5, 10, 20, 50) for variant in (BASELINE, VARIANT)]
    runs += [{"part": "D", "repeat": n, "variant": BASELINE, "clients": 10, "warmup": 30, "measured": 60,
              "sampled": sampled} for n in (1, 2) for sampled in (True, False)]
    return runs


def smoke_plan():
    short = {"warmup": 4, "measured": 5}
    runs = [{"part": "A", "repeat": 1}]
    runs += [{"part": "B", "repeat": 1, "variant": variant, "clients": 10, **short} for variant in (BASELINE, VARIANT)]
    runs += [{"part": "C", "variant": variant, "clients": clients, **short}
             for clients in (1, 50) for variant in (BASELINE, VARIANT)]
    runs += [{"part": "D", "repeat": 1, "variant": BASELINE, "clients": 10, **short, "sampled": sampled}
             for sampled in (True, False)]
    # Enough money for 20 transfers only, so a client must get a 422 and the run must fail.
    return runs + [{"part": "expected failure", "variant": BASELINE, "clients": 2, **short, "deposit": 20 * AMOUNT}]


def short_lock_plan():
    runs = [{"part": "E", "repeat": n, "variant": variant, "clients": 10, "warmup": 30, "measured": 60}
            for n in range(1, 6) for variant in (BASELINE, SHORT_LOCK)]
    return runs + [{"part": "F", "variant": variant, "clients": clients, "warmup": 15, "measured": 30}
                   for clients in (1, 2, 5, 10, 20, 50) for variant in (BASELINE, SHORT_LOCK)]


def short_lock_smoke_plan():
    short = {"warmup": 4, "measured": 5}
    runs = [{"part": "E", "repeat": 1, "variant": variant, "clients": 10, **short} for variant in (BASELINE, SHORT_LOCK)]
    runs += [{"part": "F", "variant": variant, "clients": 1, **short} for variant in (BASELINE, SHORT_LOCK)]
    runs.append({"part": "F", "variant": SHORT_LOCK, "clients": 50, **short})
    return runs + [{"part": "expected failure", "variant": SHORT_LOCK, "clients": 2, **short, "deposit": 20 * AMOUNT}]


PLANS = {"smoke": smoke_plan, "full": full_plan, "short-lock-smoke": short_lock_smoke_plan,
         "short-lock": short_lock_plan}


def smoke_checks(runs):
    sampled = [run["result"] for run in runs if run.get("result", {}).get("waits")]

    def waiters(clients):
        return [run["result"]["waits"]["average_sessions"][HEAD_WAIT] for run in runs
                if run.get("variant") in (BASELINE, SHORT_LOCK) and run["clients"] == clients and run.get("result", {}).get("waits")]

    failure = runs[-1].get("failed", "")
    return {
        "every planned run succeeded": all("result" in run for run in runs[:-1]),
        "fsync is on in every run": all(run["result"]["postgresql"]["fsync"] == "on" for run in runs
                                        if "postgresql" in run.get("result", {}) and run["part"] != "A"),
        "head-lock waiters at 10 clients": bool(waiters(10)) and min(waiters(10)) > 0,
        "no head-lock waiters at 1 client": bool(waiters(1)) and max(waiters(1)) == 0,
        "one lock holder at most, except without the head lock": all(
            run["result"]["waits"]["samples_with_more_than_one_holder"] == 0 for run in runs
            if run.get("variant") != VARIANT and run.get("result", {}).get("waits")),
        "reconciliation ok wherever the hash chain is kept": all(
            run["result"]["reconciliation"] == "ok" for run in runs
            if run.get("variant") in (BASELINE, SHORT_LOCK) and "result" in run),
        "classes add up to the application's sessions in every sample": all(
            result["waits"]["samples_where_classes_do_not_add_up"] == 0 for result in sampled),
        "every sampled statement was recognised": all(
            result["waits"]["unrecognised_statements"] == 0 for result in sampled),
        "a non-201 failed the run": "got 422, expected 201" in failure,
    }


def execute(context, run):
    if run["part"] == "A":
        return old_method_run(context)
    options = {key: run[key] for key in ("sampled", "deposit") if key in run}
    return transfer_run(context, run["variant"], run["clients"], run["warmup"], run["measured"], **options)


def medians(runs):
    groups = {}
    for run in runs:
        if run["part"] != "A" and "result" in run:
            key = (run["part"], run["variant"], run["clients"], run.get("sampled", True))
            groups.setdefault(key, []).append(run["result"])
    fields = ("requests_per_second", "mean_ms", "p50_ms", "p95_ms", "p99_ms", "max_ms")
    return [{"part": part, "variant": variant, "clients": clients, "sampled": sampled, "runs": len(results),
             **{field: statistics.median(result[field] for result in results) for field in fields}}
            for (part, variant, clients, sampled), results in groups.items()]


def suspended_seconds():
    return time.clock_gettime(time.CLOCK_BOOTTIME) - time.clock_gettime(time.CLOCK_MONOTONIC)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("plan", choices=PLANS)
    parser.add_argument("--output", type=Path, required=True, help="JSON file for every run, updated after each one")
    parser.add_argument("--java", default="java")
    parser.add_argument("--pause", type=float, default=None, help="seconds to rest before each run")
    args = parser.parse_args()
    pause = args.pause if args.pause is not None else 0 if "smoke" in args.plan else 10
    signal.signal(signal.SIGTERM, lambda *_: sys.exit("Stopped"))  # Unwind, so containers are removed.

    docker = require_local_docker()
    java, java_version = java_runtime(args.java)
    with TemporaryDirectory(prefix="ledger-latency-build-") as temp, no_suspend():
        plan = PLANS[args.plan]()
        variants = dict.fromkeys(run.get("variant", BASELINE) for run in plan)
        print("Building " + ", ".join(variants), file=sys.stderr, flush=True)
        context = {"docker": docker, "java": java, "java_version": java_version,
                   "jars": build(Path(temp), variants)}
        report = {"plan": args.plan, "environment": environment(context), "runs": []}
        for number, run in enumerate(plan, 1):
            time.sleep(pause)
            before, asleep = machine_state(), suspended_seconds()
            print(f"{before['time']} run {number}/{len(plan)}: {run}", file=sys.stderr, flush=True)
            record = {"number": number, **run, "before": before}
            try:
                record["result"] = execute(context, run)
                check(suspended_seconds() - asleep < 0.5, "The machine was suspended during the run")
            except Exception as error:  # A failed run is kept in the report with its reason, never repeated.
                record.pop("result", None)
                record["failed"] = f"{type(error).__name__}: {error}"
                print(f"  FAILED: {record['failed']}", file=sys.stderr, flush=True)
            record["after"] = machine_state()
            report["runs"].append(record)
            report["medians"] = medians(report["runs"])
            args.output.write_text(json.dumps(report, indent=1) + "\n", encoding="utf-8")
        if "smoke" in args.plan:
            report["checks"] = smoke_checks(report["runs"])
            args.output.write_text(json.dumps(report, indent=1) + "\n", encoding="utf-8")
            print(json.dumps(report["checks"], indent=2))
            return 0 if all(report["checks"].values()) else 1
    failed = [run["number"] for run in report["runs"] if "failed" in run]
    print(f"{len(plan) - len(failed)} of {len(plan)} runs succeeded; failed: {failed or 'none'}")
    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
