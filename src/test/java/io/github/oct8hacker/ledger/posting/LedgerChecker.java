package io.github.oct8hacker.ledger.posting;

import static io.github.oct8hacker.ledger.posting.PropertyViolation.require;

import io.github.oct8hacker.ledger.chain.CheckpointStore.Anchor;
import io.github.oct8hacker.ledger.reconciliation.ReconciliationResponse;
import io.github.oct8hacker.ledger.reconciliation.ReconciliationService;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** Compares the whole database with the model. Its SQL is written here, not shared with production code. */
final class LedgerChecker {

    private static final String STORED = "c: stored balances";
    private static final String ZERO_SUM = "d: balances sum to zero";
    private static final String COUNTS = "e: transaction, entry and chain counts";
    private static final String ENTRIES = "f: ledger entries";
    private static final String RECONCILIATION = "g: reconciliation";

    private static final Anchor GENESIS = new Anchor(0, null, "0".repeat(64), Instant.EPOCH);

    private record Counts(long transactions, long entries, long head) {
    }

    private final JdbcTemplate db;
    private final ReconciliationService reconciliation;

    LedgerChecker(JdbcTemplate db, ReconciliationService reconciliation) {
        this.db = db;
        this.reconciliation = reconciliation;
    }

    /** Checks c, d and e: cheap enough to run after every operation. */
    void checkBalances(LedgerModel model, LedgerSession session) {
        Map<UUID, Long> stored = balances("SELECT id, stored_balance FROM accounts");
        requireBalances(STORED, "has the stored balance", stored, model, session);
        require(db.queryForObject("SELECT count(*) FROM accounts WHERE account_type = 'wallet' AND stored_balance < 0",
                Long.class) == 0, STORED, "a wallet is negative");
        db.query("SELECT currency, SUM(stored_balance) AS total FROM accounts GROUP BY currency", row -> {
            require(row.getLong("total") == 0, ZERO_SUM,
                    row.getString("currency") + " balances sum to " + row.getLong("total"));
        });
        Counts counts = db.queryForObject("SELECT (SELECT count(*) FROM transactions), "
                + "(SELECT count(*) FROM ledger_entries), (SELECT last_seq FROM chain_head WHERE id = 1)",
                (row, index) -> new Counts(row.getLong(1), row.getLong(2), row.getLong(3)));
        long expected = model.transactions().size();
        require(counts.equals(new Counts(expected, 2 * expected, 2 * expected)), COUNTS,
                "the model has " + expected + " transactions, the ledger has " + counts);
    }

    /** Checks f and g: the entries themselves, then the production reconciliation. */
    void checkLedger(LedgerModel model, LedgerSession session, List<Anchor> anchors) {
        Map<UUID, Long> entries = balances("""
                SELECT a.id, COALESCE(SUM(e.amount) FILTER (WHERE e.direction = 'C'), 0)
                    - COALESCE(SUM(e.amount) FILTER (WHERE e.direction = 'D'), 0)
                FROM accounts a LEFT JOIN ledger_entries e ON e.account_id = a.id GROUP BY a.id
                """);
        requireBalances(ENTRIES, "has entries that sum to", entries, model, session);
        reconcile(anchors);
    }

    /** Check g: all four reconciliation checks pass. */
    void reconcile(List<Anchor> anchors) {
        ReconciliationResponse scan = reconciliation.scan(anchors);
        require("ok".equals(scan.status()) && scan.checks().size() == 4
                && scan.checks().stream().allMatch(check -> "pass".equals(check.result())), RECONCILIATION,
                scan.status() + " " + scan.checks().stream().filter(check -> !"pass".equals(check.result())).toList());
    }

    /** The genesis checkpoint and, once there are entries, one at the current tip (ADR-004). */
    List<Anchor> captureAnchors() {
        List<Anchor> anchors = new ArrayList<>(List.of(GENESIS));
        Optional<Anchor> tip = db.query("SELECT e.chain_seq, e.id, encode(e.entry_hash, 'hex'), e.created_at "
                + "FROM chain_head h JOIN ledger_entries e ON e.chain_seq = h.last_seq WHERE h.id = 1",
                (row, index) -> new Anchor(row.getLong(1), row.getObject(2, UUID.class), row.getString(3),
                        row.getObject(4, OffsetDateTime.class).toInstant())).stream().findFirst();
        tip.ifPresent(anchors::add);
        return List.copyOf(anchors);
    }

    private Map<UUID, Long> balances(String sql) {
        Map<UUID, Long> balances = new HashMap<>();
        db.query(sql, row -> {
            balances.put(row.getObject(1, UUID.class), row.getLong(2));
        });
        return balances;
    }

    private static void requireBalances(String check, String what, Map<UUID, Long> actual, LedgerModel model,
            LedgerSession session) {
        Map<String, Long> expected = model.balances();
        expected.forEach((name, balance) -> require(balance.equals(actual.get(session.account(name))), check,
                name + " " + what + " " + actual.get(session.account(name)) + ", the model says " + balance));
        require(actual.size() == expected.size(), check,
                "there are " + actual.size() + " accounts, the model has " + expected.size());
    }
}
