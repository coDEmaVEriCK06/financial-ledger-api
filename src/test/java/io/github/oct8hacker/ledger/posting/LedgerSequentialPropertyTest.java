package io.github.oct8hacker.ledger.posting;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.oct8hacker.ledger.chain.CheckpointStore.Anchor;
import io.github.oct8hacker.ledger.posting.LedgerModel.Action;
import io.github.oct8hacker.ledger.posting.LedgerModel.Expected;
import io.github.oct8hacker.ledger.posting.OperationGenerator.Sequence;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Random sequences of deposits, transfers, reversals and retries, one operation at a time. After every
 * operation the outcome and the whole database must match {@link LedgerModel}. A failing sequence is shrunk and
 * printed with the command that replays it.
 */
@Tag("FR-1.11")
@Tag("FR-2.4")
@Tag("FR-2.5")
@Tag("FR-2.6")
@Tag("FR-2.7")
@Tag("FR-2.10")
@Tag("FR-2.12")
@Tag("FR-4.4")
@Tag("FR-4.5")
@Tag("FR-4.6")
@Tag("FR-5")
class LedgerSequentialPropertyTest extends LedgerPropertyTestBase {

    private static final int MAX_REPLAYS = 500;

    /** Outcomes that the default run must reach at least once, or it would not be testing them. */
    private static final List<String> REQUIRED_OUTCOMES = List.of("posted deposit", "posted transfer",
            "posted reversal", "same-key replay", "reference replay", "payload mismatch", "INSUFFICIENT_FUNDS",
            "CURRENCY_MISMATCH", "SAME_WALLET", "REFERENCE_ID_REUSED", "NOT_REVERSIBLE", "ALREADY_REVERSED",
            "WALLET_NOT_FOUND", "TRANSFER_NOT_FOUND");

    private final Map<String, Integer> outcomes = new TreeMap<>();
    private int sent;
    private int skipped;

    @Test
    void everySequenceMatchesTheModel() {
        System.out.println("Sequential property: base seed " + PropertySettings.baseSeed());
        List<Long> seeds = PropertySettings.seeds(PropertySettings.sequences());
        long start = System.nanoTime();
        for (long seed : seeds) {
            Sequence sequence = OperationGenerator.sequence(seed);
            if (PropertySettings.sequences() == 1) {
                System.out.println("Sequential property, seed " + seed + ":\n  " + String.join("\n  ",
                        LedgerModel.describe(sequence.currencies(), sequence.operations())));
            }
            try {
                run(sequence, this::count);
            } catch (PropertyViolation violation) {
                throw shrunk(sequence, violation);
            }
        }
        System.out.printf("Sequential property: %d sequences, %d operations sent, 0 violations, %.1f s "
                + "(%d more steps had nothing to refer to)%n", seeds.size(), sent,
                (System.nanoTime() - start) / 1e9, skipped);
        System.out.println("Sequential property outcomes: " + outcomes);
        if (PropertySettings.sequences() >= PropertySettings.DEFAULT_SEQUENCES) {
            assertThat(outcomes.keySet()).as("outcomes reached").containsAll(REQUIRED_OUTCOMES);
        }
    }

    private void run(Sequence sequence, BiConsumer<Action, Expected> counter) {
        LedgerModel model = new LedgerModel(sequence.currencies());
        LedgerSession session = newSession(sequence.seed(), sequence.currencies());
        try {
            List<Anchor> anchors = runInOrder(session, model, sequence.operations(), counter);
            checker.checkLedger(model, session, anchors);
        } catch (RuntimeException ex) {
            throw new PropertyViolation("unexpected error", PropertyViolation.summary(ex), ex);
        }
    }

    private void count(Action action, Expected expected) {
        if (expected instanceof Expected.Nothing) {
            skipped++;
            return;
        }
        sent++;
        outcomes.merge(switch (expected) {
            case Expected.Nothing nothing -> throw new IllegalStateException("Nothing was sent");
            case Expected.Posted posted -> "posted " + (action instanceof Action.Keyed keyed
                    ? keyed.payload() instanceof LedgerModel.DepositPayload ? "deposit" : "transfer" : "reversal");
            case Expected.ReferenceReplay replay -> "reference replay";
            case Expected.SameKeyReplay replay -> "same-key replay";
            case Expected.PayloadMismatch mismatch -> "payload mismatch";
            case Expected.Rejected rejected -> rejected.reason().name();
        }, 1, Integer::sum);
    }

    private AssertionError shrunk(Sequence sequence, PropertyViolation first) {
        PropertyViolation[] last = {first};
        Shrinker.Result<Operation> result = Shrinker.shrink(sequence.operations(), Operation::smaller, candidate -> {
            try {
                run(new Sequence(sequence.seed(), sequence.currencies(), candidate), (action, expected) -> { });
                return false;
            } catch (PropertyViolation violation) {
                last[0] = violation;
                return true;
            }
        }, MAX_REPLAYS);
        StringBuilder message = new StringBuilder("Violated check ").append(last[0].getMessage())
                .append("\nSeed ").append(sequence.seed()).append(", wallets ").append(sequence.currencies())
                .append("\nShrunk from ").append(sequence.operations().size()).append(" to ")
                .append(result.steps().size()).append(" operations in ").append(result.replays())
                .append(" replays:");
        List<String> steps = LedgerModel.describe(sequence.currencies(), result.steps());
        for (int i = 0; i < steps.size(); i++) {
            message.append("\n  ").append(i + 1).append(". ").append(steps.get(i));
        }
        message.append("\nThe full sequence first violated ").append(first.getMessage())
                .append("\nReplay it: ").append(PropertySettings.replaySequence(sequence.seed()));
        return new AssertionError(message.toString(), last[0]);
    }
}
