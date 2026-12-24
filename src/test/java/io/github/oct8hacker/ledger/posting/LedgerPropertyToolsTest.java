package io.github.oct8hacker.ledger.posting;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.oct8hacker.ledger.posting.LedgerModel.Expected;
import io.github.oct8hacker.ledger.posting.Operation.Amount;
import io.github.oct8hacker.ledger.posting.PostingOutcome.Rejection;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** The generator, the shrinker and the model's order of checks, without a database. */
class LedgerPropertyToolsTest {

    private static final int NEW = Operation.NEW_REFERENCE;

    @Test
    void theShrinkerKeepsExactlyTheTwoOperationsThatFail() {
        List<Integer> failing = IntStream.rangeClosed(1, 30).boxed().toList();

        Shrinker.Result<Integer> result = Shrinker.shrink(failing, step -> List.of(),
                steps -> steps.contains(7) && steps.contains(23), 500);

        assertThat(result.steps()).containsExactly(7, 23);
        assertThat(result.replays()).isLessThanOrEqualTo(500);
    }

    @Test
    void theShrinkerThenTriesSmallerAmounts() {
        List<Operation> failing = List.of(new Operation.Deposit(0, 500, NEW),
                new Operation.Transfer(0, 1, new Amount.Fixed(100), NEW), new Operation.RetrySameKey(0));

        Shrinker.Result<Operation> result = Shrinker.shrink(failing, Operation::smaller,
                steps -> steps.stream().anyMatch(step -> step instanceof Operation.Deposit deposit
                        && deposit.amount() >= 10), 500);

        assertThat(result.steps()).containsExactly(new Operation.Deposit(0, 10, NEW));
    }

    @Test
    void theShrinkerStopsAtTheReplayLimit() {
        List<Integer> failing = IntStream.range(0, 30).boxed().toList();

        assertThat(Shrinker.shrink(failing, step -> List.of(), steps -> steps.size() == 30, 5).replays())
                .isEqualTo(5);
    }

    @Test
    void theSameSeedGivesTheSameOperations() {
        for (long seed = 0; seed < 50; seed++) {
            assertThat(OperationGenerator.sequence(seed)).isEqualTo(OperationGenerator.sequence(seed));
            assertThat(OperationGenerator.batch(seed)).isEqualTo(OperationGenerator.batch(seed));
        }
        assertThat(OperationGenerator.sequence(1).operations())
                .isNotEqualTo(OperationGenerator.sequence(2).operations());
    }

    @Test
    void theModelReportsAnUnknownWalletBeforeAReusedReference() {
        assertThat(decide(new Operation.Deposit(0, 100, NEW),
                new Operation.Transfer(0, Operation.UNKNOWN_WALLET, new Amount.Fixed(1), 0),
                new Operation.Transfer(0, 0, new Amount.Fixed(1), 0))).containsExactly(new Expected.Posted(0),
                new Expected.Rejected(Rejection.WALLET_NOT_FOUND),
                new Expected.Rejected(Rejection.REFERENCE_ID_REUSED));
    }

    @Test
    void theModelReplaysAStoredRejectionAfterTheWalletWasFunded() {
        assertThat(decide(new Operation.Transfer(0, 1, new Amount.Fixed(5), NEW),
                new Operation.Deposit(0, 100, NEW), new Operation.RetrySameKey(0), new Operation.RetryNewKey(0)))
                .containsExactly(new Expected.Rejected(Rejection.INSUFFICIENT_FUNDS), new Expected.Posted(0),
                        new Expected.SameKeyReplay(0), new Expected.Posted(1));
    }

    private static List<Expected> decide(Operation... operations) {
        LedgerModel model = new LedgerModel(List.of("INR", "INR", "USD"));
        return List.of(operations).stream().map(operation -> model.decide(model.resolve(operation))).toList();
    }
}
