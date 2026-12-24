package io.github.oct8hacker.ledger.posting;

import static io.github.oct8hacker.ledger.posting.PropertyViolation.require;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.oct8hacker.ledger.chain.CheckpointStore.Anchor;
import io.github.oct8hacker.ledger.idempotency.StoredResponse;
import io.github.oct8hacker.ledger.posting.LedgerModel.Action;
import io.github.oct8hacker.ledger.posting.LedgerSession.Kind;
import io.github.oct8hacker.ledger.posting.LedgerSession.Observed;
import io.github.oct8hacker.ledger.posting.OperationGenerator.Batch;
import io.github.oct8hacker.ledger.posting.PostingOutcome.Rejection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Random batches of operations on 8 threads released together, with reconciliation scanning all the while. The
 * model cannot predict the order, so it only adds up what the ledger says it posted; the database must match
 * that sum exactly, and {@link RefusalChecker} must find every other result justified. A failing batch is
 * printed with the command that replays it, but not shrunk, because the thread timing is different every time.
 */
@Tag("FR-1.11")
@Tag("FR-2.8")
@Tag("FR-2.9")
@Tag("FR-2.12")
@Tag("FR-3.1")
@Tag("FR-3.2")
@Tag("FR-3.5")
@Tag("FR-4.4")
@Tag("FR-5.6")
class LedgerConcurrentPropertyTest extends LedgerPropertyTestBase {

    /** One connection each, plus one for the scanning thread: 9 of the Hikari pool's 10. */
    private static final int THREADS = 8;
    private static final String RESULT = "a: concurrent result";
    private static final String ONCE = "at most one posting";

    /** Outcomes that a default run must reach. None depends on two threads meeting at the right moment. */
    private static final List<String> REQUIRED_OUTCOMES = List.of("posted deposit", "posted transfer",
            "posted reversal", "reference replay", "INSUFFICIENT_FUNDS", "ALREADY_REVERSED");

    private final Map<String, Integer> outcomes = new TreeMap<>();
    private int operations;
    private int scans;

    @Test
    void everyBatchAddsUpToWhatTheLedgerPosted() throws Exception {
        System.out.println("Concurrent property: base seed " + PropertySettings.baseSeed());
        List<Long> seeds = PropertySettings.seeds(PropertySettings.batches());
        long start = System.nanoTime();
        for (long seed : seeds) {
            run(OperationGenerator.batch(seed));
        }
        System.out.printf("Concurrent property: %d batches, %d operations sent, %d scans, 0 violations, "
                + "%.1f s%n", seeds.size(), operations, scans, (System.nanoTime() - start) / 1e9);
        System.out.println("Concurrent property outcomes: " + outcomes);
        if (PropertySettings.batches() >= PropertySettings.DEFAULT_BATCHES) {
            assertThat(outcomes.keySet()).as("outcomes reached").containsAll(REQUIRED_OUTCOMES);
        }
    }

    private void run(Batch batch) throws Exception {
        LedgerModel model = new LedgerModel(batch.currencies());
        LedgerSession session = newSession(batch.seed(), batch.currencies());
        List<Action> actions = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        try {
            runInOrder(session, model, batch.setup(), (action, expected) -> { });
            // Every index is resolved now, against the state the threads start from.
            for (Operation operation : batch.operations()) {
                Action action = model.resolve(operation);
                if (!(action instanceof Action.Nothing)) {
                    actions.add(action);
                    lines.add(operation.getClass().getSimpleName() + ": " + model.describe(action));
                }
            }
            if (PropertySettings.batches() == 1) {
                System.out.println("Concurrent property, seed " + batch.seed() + ":\n  "
                        + String.join("\n  ", LedgerModel.describe(batch.currencies(), batch.setup()))
                        + "\n  then together:\n  " + String.join("\n  ", lines));
            }
            List<Anchor> anchors = checker.captureAnchors();
            RefusalChecker refusals = new RefusalChecker(model, session);
            List<Observed> results = runTogether(session, actions, anchors, lines);
            verify(session, model, actions, results);
            refusals.check(actions, results);
            requireSameBytes(session, actions, results);
            checker.checkBalances(model, session);
            checker.checkLedger(model, session, anchors);
        } catch (PropertyViolation ex) {
            throw new AssertionError(message(batch, lines, ex.getMessage()), ex);
        } catch (RuntimeException ex) {
            throw new AssertionError(message(batch, lines, "[unexpected error] " + PropertyViolation.summary(ex)), ex);
        }
    }

    /** Runs every action on the threads and scans until they are done. {@code lines} gets each result added. */
    private List<Observed> runTogether(LedgerSession session, List<Action> actions, List<Anchor> anchors,
            List<String> lines) throws InterruptedException {
        ExecutorService threads = Executors.newFixedThreadPool(THREADS);
        ExecutorService scanner = Executors.newSingleThreadExecutor();
        CountDownLatch start = new CountDownLatch(1);
        AtomicBoolean done = new AtomicBoolean();
        try {
            List<Future<Observed>> futures = new ArrayList<>();
            for (Action action : actions) {
                futures.add(threads.submit(() -> {
                    start.await();
                    return session.execute(action);
                }));
            }
            Future<Integer> scanning = scanner.submit(() -> {
                start.await();
                int count = 0;
                do {
                    checker.reconcile(anchors);
                    count++;
                } while (!done.get());
                return count;
            });
            start.countDown();
            List<Observed> results = new ArrayList<>();
            PropertyViolation failure = null;
            for (int i = 0; i < futures.size(); i++) {
                try {
                    results.add(futures.get(i).get(60, TimeUnit.SECONDS));
                    lines.set(i, lines.get(i) + " -> " + results.getLast());
                } catch (ExecutionException | TimeoutException ex) {
                    lines.set(i, lines.get(i) + " -> " + PropertyViolation.summary(ex));
                    failure = failure != null ? failure
                            : new PropertyViolation(RESULT, "operation " + (i + 1) + " failed: "
                                    + PropertyViolation.summary(ex), ex);
                }
            }
            done.set(true);
            try {
                scans += scanning.get(60, TimeUnit.SECONDS);
            } catch (ExecutionException | TimeoutException ex) {
                failure = failure != null ? failure
                        : new PropertyViolation("g: reconciliation during the batch",
                                PropertyViolation.summary(ex), ex);
            }
            if (failure != null) {
                throw failure;
            }
            return results;
        } finally {
            done.set(true);
            threads.shutdownNow();
            scanner.shutdownNow();
        }
    }

    /** Checks every result on its own, then that nothing was posted twice, and adds the postings to the model. */
    private void verify(LedgerSession session, LedgerModel model, List<Action> actions, List<Observed> results) {
        // What the setup posted counts too: a retry of one of its requests must not post again.
        Set<Integer> keys = new HashSet<>();
        Set<Integer> references = new HashSet<>();
        for (int i = 0; i < model.transactions().size(); i++) {
            keys.add(i);
            references.add(model.transactions().get(i).payload().reference());
        }
        Set<Integer> reversed = new HashSet<>();
        for (int i = 0; i < actions.size(); i++) {
            Observed observed = results.get(i);
            requireNormal(observed);
            operations++;
            outcomes.merge(outcome(actions.get(i), observed), 1, Integer::sum);
            if (observed.isNewPosting()) {
                switch (actions.get(i)) {
                    case Action.Keyed keyed -> {
                        require(keys.add(keyed.key()), ONCE, "key " + keyed.key() + " posted twice");
                        require(references.add(keyed.payload().reference()), ONCE,
                                "reference " + keyed.payload().reference() + " posted twice");
                    }
                    case Action.Reversal reversal -> require(reversed.add(reversal.transaction()), ONCE,
                            "transaction " + reversal.transaction() + " was reversed twice");
                    case Action.Nothing nothing -> throw new IllegalStateException("Nothing was executed");
                }
                session.recordPosting(model.post(actions.get(i)), observed, model);
            }
            if (actions.get(i) instanceof Action.Keyed keyed && observed.kind() == Kind.RESPONDED) {
                session.rememberFirstResponse(keyed.key(), observed.response());
            }
        }
    }

    /** The same names as in the sequential test. */
    private static String outcome(Action action, Observed observed) {
        return switch (observed.kind()) {
            case REPLAYED -> "same-key replay";
            case PAYLOAD_MISMATCH -> "payload mismatch";
            case IN_PROGRESS -> "in progress";
            case UNAVAILABLE -> "unavailable";
            case RESPONDED -> switch (observed.outcome()) {
                case "posted" -> "posted " + (action instanceof Action.Keyed keyed
                        ? keyed.payload() instanceof LedgerModel.DepositPayload ? "deposit" : "transfer" : "reversal");
                case "replay" -> "reference replay";
                default -> observed.value();
            };
        };
    }

    private static void requireSameBytes(LedgerSession session, List<Action> actions, List<Observed> results) {
        for (int i = 0; i < actions.size(); i++) {
            if (actions.get(i) instanceof Action.Keyed keyed && results.get(i).kind() == Kind.REPLAYED) {
                session.requireSameBytes(keyed.key(), results.get(i));
            }
        }
    }

    /** A 201, a 200, a business rejection with its own status, a same-key replay or mismatch, or in progress. */
    private static void requireNormal(Observed observed) {
        require(observed.kind() != Kind.UNAVAILABLE, RESULT, "a claim was unavailable");
        if (observed.kind() == Kind.RESPONDED) {
            StoredResponse response = observed.response();
            boolean normal = switch (observed.outcome()) {
                case "posted" -> response.status() == 201;
                case "replay" -> response.status() == 200;
                case "rejected" -> Arrays.stream(Rejection.values()).anyMatch(reason ->
                        reason.name().equals(observed.value())
                                && LedgerSession.status(reason) == response.status());
                default -> false;
            };
            require(normal, RESULT, "unexpected response " + observed);
        }
    }

    private static String message(Batch batch, List<String> lines, String violation) {
        StringBuilder message = new StringBuilder("Violated check ").append(violation)
                .append("\nSeed ").append(batch.seed()).append(", wallets ").append(batch.currencies())
                .append("\nSetup, one at a time:");
        LedgerModel.describe(batch.currencies(), batch.setup()).forEach(line -> message.append("\n  ").append(line));
        message.append("\nThen on ").append(THREADS).append(" threads, not shrunk:");
        for (int i = 0; i < lines.size(); i++) {
            message.append("\n  ").append(i + 1).append(". ").append(lines.get(i));
        }
        return message.append("\nReplay it (the thread timing will differ): ")
                .append(PropertySettings.replayBatch(batch.seed())).toString();
    }
}
