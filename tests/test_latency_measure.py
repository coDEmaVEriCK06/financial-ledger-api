"""The wait classes and averages of scripts/latency/measure.py."""

from pathlib import Path
import sys

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts" / "latency"))

import measure  # noqa: E402

LOCK_HEAD = "SELECT last_seq,last_hash FROM chain_head WHERE id=1 FOR UPDATE"
LOCK_WALLETS = ("SELECT id, account_type, currency, stored_balance FROM accounts WHERE id IN ($1, $2) "
                "ORDER BY id FOR UPDATE")
INSERT_ENTRY = "INSERT INTO ledger_entries (id, transaction_id) VALUES ($1,$2)"


@pytest.mark.parametrize(("state", "wait_type", "wait_event", "query", "touched_head", "expected"), [
    ("active", "Lock", "tuple", LOCK_HEAD, True, measure.HEAD_WAIT),
    ("active", "Lock", "transactionid", LOCK_HEAD, True, measure.HEAD_WAIT),
    ("active", "", "", LOCK_HEAD, True, measure.HEAD_STATEMENT),
    ("idle in transaction", "Client", "ClientRead", LOCK_HEAD, True, measure.HOLD_APP),
    ("active", "", "", INSERT_ENTRY, True, measure.HOLD_RUNNING),
    ("active", "LWLock", "WALInsert", INSERT_ENTRY, True, measure.HOLD_OTHER_WAIT),
    ("active", "IO", "WalSync", "COMMIT", True, measure.HOLD_COMMIT),
    ("active", "", "", "COMMIT", True, measure.HOLD_COMMIT),
    ("active", "IO", "WalSync", "COMMIT", False, measure.OTHER_WORK),
    ("active", "Lock", "transactionid", LOCK_WALLETS, False, measure.OTHER_LOCK_WAIT),
    ("idle in transaction", "Client", "ClientRead", "SET LOCAL lock_timeout = '2s'", False, measure.OTHER_WORK),
    ("idle", "Client", "ClientRead", "COMMIT", False, measure.IDLE),
])
def test_classify(state, wait_type, wait_event, query, touched_head, expected):
    assert measure.classify(state, wait_type, wait_event, query, touched_head) == expected


def test_the_short_lock_version_updates_balances_before_it_holds_the_head():
    balance = "UPDATE accounts SET stored_balance = stored_balance + $1 WHERE id = $2"
    assert measure.classify("active", "", "", balance, True) == measure.HOLD_RUNNING
    assert measure.classify("active", "", "", balance, False, measure.SHORT_LOCK) == measure.OTHER_WORK
    assert measure.classify("active", "", "", INSERT_ENTRY, True, measure.SHORT_LOCK) == measure.HOLD_RUNNING
    assert measure.classify("active", "IO", "WalSync", "COMMIT", True, measure.SHORT_LOCK) == measure.HOLD_COMMIT


def test_samples_outside_the_window_are_ignored_and_classes_add_up():
    sample = ["L\t1", "L\t2", "A\t1\tactive\tIO\tWalSync\tCOMMIT", f"A\t2\tactive\tLock\ttuple\t{LOCK_HEAD}",
              "A\t3\tidle\tClient\tClientRead\tCOMMIT"]
    waits = measure.read_samples(sample + ["T\t5\t3"] + sample + ["T\t10\t3"] + sample + ["T\t11\t4"], 10, 20)
    assert waits["samples"] == 2
    assert waits["average_sessions"][measure.HEAD_WAIT] == 1
    assert waits["average_sessions"][measure.HOLD_COMMIT] == 1
    assert waits["samples_where_classes_do_not_add_up"] == 1
    assert waits["unrecognised_statements"] == 0


def test_share_is_waiters_over_requests_in_flight():
    averages = dict.fromkeys(measure.CLASSES, 0) | {measure.HEAD_WAIT: 6, measure.HOLD_RUNNING: 1}
    share = measure.head_lock_share(500, 20, {"average_sessions": averages})
    assert share["average_requests_in_flight"] == 10
    assert share["share_of_request_time_waiting_for_head_lock"] == 0.6
    assert share["head_lock_wait_ms_per_request"] == 12
    assert share["head_lock_hold_ms_per_request"] == 2
