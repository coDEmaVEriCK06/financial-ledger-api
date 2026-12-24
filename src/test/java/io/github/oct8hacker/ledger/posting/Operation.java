package io.github.oct8hacker.ledger.posting;

import java.util.List;
import java.util.stream.LongStream;

/**
 * One step of a generated sequence. Wallets, earlier requests and earlier transactions are plain indexes that
 * {@link LedgerModel} resolves by modulo when the step runs, so any sub-list of a sequence is still a valid
 * sequence. A step with nothing to refer to does nothing.
 */
sealed interface Operation {

    /** A wallet index for an ID that does not exist. */
    int UNKNOWN_WALLET = -1;

    /** A reference index for a new reference_id; any other index reuses the reference of an earlier request. */
    int NEW_REFERENCE = -1;

    /** The highest amount the API accepts (IF-2). */
    long API_MAXIMUM = 100_000_000;

    /** A transfer amount: fixed, or relative to the source balance when the step runs (at least 1). */
    sealed interface Amount {
        record Fixed(long value) implements Amount {
        }

        record SourceBalance() implements Amount {
        }

        record SourceBalancePlusOne() implements Amount {
        }
    }

    /** What a reversal points at. */
    enum Target {
        TRANSFER, REVERSED_TRANSFER, DEPOSIT, REVERSAL, UNKNOWN
    }

    record Deposit(int wallet, long amount, int reference) implements Operation {
        @Override
        public List<Operation> smaller() {
            return smallerThan(amount).<Operation>mapToObj(value -> new Deposit(wallet, value, reference)).toList();
        }
    }

    record Transfer(int source, int destination, Amount amount, int reference) implements Operation {
        @Override
        public List<Operation> smaller() {
            List<Amount> amounts = switch (amount) {
                case Amount.Fixed fixed -> smallerThan(fixed.value()).<Amount>mapToObj(Amount.Fixed::new).toList();
                case Amount.SourceBalance balance -> List.of(new Amount.Fixed(1));
                case Amount.SourceBalancePlusOne more -> List.of(new Amount.Fixed(1), new Amount.SourceBalance());
            };
            return amounts.stream().<Operation>map(value -> new Transfer(source, destination, value, reference))
                    .toList();
        }
    }

    record Reverse(Target target, int index) implements Operation {
    }

    /** The same key and payload as an earlier deposit or transfer. */
    record RetrySameKey(int request) implements Operation {
    }

    /** A new key with the reference_id and payload of an earlier request. */
    record RetryNewKey(int request) implements Operation {
    }

    /** The key of an earlier request, with {@code extra} added to its amount. */
    record SameKeyChangedAmount(int request, long extra) implements Operation {
        @Override
        public List<Operation> smaller() {
            return smallerThan(extra).<Operation>mapToObj(value -> new SameKeyChangedAmount(request, value)).toList();
        }
    }

    /** A new key with the reference_id of an earlier request, with {@code extra} added to its amount. */
    record SameReferenceChangedAmount(int request, long extra) implements Operation {
        @Override
        public List<Operation> smaller() {
            return smallerThan(extra).<Operation>mapToObj(value -> new SameReferenceChangedAmount(request, value))
                    .toList();
        }
    }

    /** The same step with a smaller amount, smallest first, for the {@link Shrinker}. */
    default List<Operation> smaller() {
        return List.of();
    }

    private static LongStream smallerThan(long amount) {
        return LongStream.of(1, 10, 100, amount / 2).filter(value -> value > 0 && value < amount).distinct().sorted();
    }
}
