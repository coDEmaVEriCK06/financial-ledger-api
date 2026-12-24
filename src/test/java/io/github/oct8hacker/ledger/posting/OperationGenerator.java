package io.github.oct8hacker.ledger.posting;

import io.github.oct8hacker.ledger.posting.Operation.Amount;
import io.github.oct8hacker.ledger.posting.Operation.Target;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;

/**
 * Builds random sequences and batches from a seed. {@link Random}'s algorithm is part of its specification, so
 * a seed gives the same operations on every machine.
 */
final class OperationGenerator {

    static final int MAX_LENGTH = 30;
    static final int BATCH_SIZE = 40;

    /** One sequential case: the wallets, by currency, and the steps. */
    record Sequence(long seed, List<String> currencies, List<Operation> operations) {
    }

    /** One concurrent case: {@code setup} runs one step at a time, then {@code operations} run together. */
    record Batch(long seed, List<String> currencies, List<Operation> setup, List<Operation> operations) {
    }

    private static final long[] DEPOSITS = {1, 50, 100, 500};
    private static final long[] TRANSFERS = {1, 2, 5, 10, 50, 100};
    private static final long[] EXTRAS = {1, 10};

    private final Random random;
    private final List<String> currencies;
    private boolean reversalTried;

    private OperationGenerator(long seed) {
        random = new Random(mix(seed));
        List<String> wallets = new ArrayList<>();
        wallets.addAll(List.of("INR", "INR", "INR").subList(0, 2 + random.nextInt(2)));
        wallets.addAll(List.of("USD", "USD").subList(0, 1 + random.nextInt(2)));
        currencies = List.copyOf(wallets);
    }

    static Sequence sequence(long seed) {
        OperationGenerator generator = new OperationGenerator(seed);
        int length = 1 + generator.random.nextInt(MAX_LENGTH);
        return new Sequence(seed, generator.currencies, IntStream.range(0, length).mapToObj(generator::step)
                .toList());
    }

    static Batch batch(long seed) {
        OperationGenerator generator = new OperationGenerator(seed);
        List<Operation> setup = generator.setup();
        return new Batch(seed, generator.currencies, setup, generator.races(setup.size()));
    }

    /** Neighbouring seeds give {@link Random} similar first values, so spread them (SplitMix64's finalizer). */
    private static long mix(long seed) {
        long mixed = (seed ^ (seed >>> 30)) * 0xbf58476d1ce4e5b9L;
        mixed = (mixed ^ (mixed >>> 27)) * 0x94d049bb133111ebL;
        return mixed ^ (mixed >>> 31);
    }

    /** The first steps are mostly deposits, so that later transfers have money to move. */
    private Operation step(int position) {
        return position < 3 && chance(70) ? deposit() : next();
    }

    private Operation next() {
        int roll = random.nextInt(100);
        if (roll < 17) {
            return deposit();
        }
        if (roll < 53) {
            return transfer();
        }
        if (roll < 74) {
            return new Operation.Reverse(target(), index());
        }
        if (roll < 81) {
            return new Operation.RetrySameKey(index());
        }
        if (roll < 89) {
            return new Operation.RetryNewKey(index());
        }
        if (roll < 94) {
            return new Operation.SameKeyChangedAmount(index(), pick(EXTRAS));
        }
        return new Operation.SameReferenceChangedAmount(index(), pick(EXTRAS));
    }

    private Operation deposit() {
        return new Operation.Deposit(chance(6) ? Operation.UNKNOWN_WALLET : anyWallet(),
                chance(4) ? Operation.API_MAXIMUM : pick(DEPOSITS), reference());
    }

    private Operation transfer() {
        int source = anyWallet();
        int destination;
        int roll = random.nextInt(100);
        if (roll < 78) {
            // A lone USD wallet has no partner, so an INR wallet sends instead.
            source = other(source) == source ? 0 : source;
            destination = other(source);
        } else if (roll < 88) {
            destination = anyWallet();
        } else if (roll < 94) {
            destination = source;
        } else {
            destination = Operation.UNKNOWN_WALLET;
            if (random.nextBoolean()) {
                destination = source;
                source = Operation.UNKNOWN_WALLET;
            }
        }
        return new Operation.Transfer(source, destination, amount(), reference());
    }

    private Amount amount() {
        int roll = random.nextInt(100);
        if (roll < 76) {
            return new Amount.Fixed(pick(TRANSFERS));
        }
        if (roll < 79) {
            return new Amount.Fixed(Operation.API_MAXIMUM);
        }
        return roll < 90 ? new Amount.SourceBalance() : new Amount.SourceBalancePlusOne();
    }

    /** Once a transfer may have been reversed, often tries the same thing again. */
    private Target target() {
        int roll = random.nextInt(100);
        if (roll < 75) {
            boolean again = reversalTried && chance(55);
            reversalTried = true;
            return again ? Target.REVERSED_TRANSFER : Target.TRANSFER;
        }
        if (roll < 85) {
            return Target.DEPOSIT;
        }
        return roll < 92 ? Target.REVERSAL : Target.UNKNOWN;
    }

    /** Usually a new reference_id, sometimes one that an earlier, different request already used. */
    private int reference() {
        return chance(8) ? index() : Operation.NEW_REFERENCE;
    }

    /** Money in every wallet, then four small transfers that later steps can reverse. */
    private List<Operation> setup() {
        List<Operation> steps = new ArrayList<>();
        for (int wallet = 0; wallet < currencies.size(); wallet++) {
            steps.add(new Operation.Deposit(wallet, 100 + random.nextInt(400), Operation.NEW_REFERENCE));
        }
        for (int i = 0; i < 4; i++) {
            steps.add(new Operation.Transfer(i % 2, 1 - i % 2, new Amount.Fixed(1 + random.nextInt(20)),
                    Operation.NEW_REFERENCE));
        }
        return steps;
    }

    /**
     * Two rounds of the races this property is about, eight steps each so that a round fills the threads, then
     * random steps. Requests are numbered in list order, setup first, so a retry can name the one it races.
     */
    private List<Operation> races(int setupRequests) {
        List<Operation> steps = new ArrayList<>();
        for (int round = 0; round < 2; round++) {
            // Three transfers of everything one wallet holds: at most one of them can succeed on that money.
            for (int i = 0; i < 3; i++) {
                steps.add(new Operation.Transfer(round, other(round), new Amount.SourceBalance(),
                        Operation.NEW_REFERENCE));
            }
            int reversed = index();
            steps.add(new Operation.Reverse(Target.TRANSFER, reversed));
            steps.add(new Operation.Reverse(Target.TRANSFER, reversed));
            // Each round sends five requests with a key of their own; the deposit is the fourth.
            int deposit = setupRequests + round * 5 + 3;
            steps.add(new Operation.Deposit(anyWallet(), pick(DEPOSITS), Operation.NEW_REFERENCE));
            steps.add(new Operation.RetrySameKey(deposit));
            steps.add(new Operation.RetryNewKey(deposit));
        }
        while (steps.size() < BATCH_SIZE) {
            steps.add(next());
        }
        return steps;
    }

    private int anyWallet() {
        return random.nextInt(currencies.size());
    }

    /** Another wallet in the same currency, or the same wallet when there is no other. */
    private int other(int wallet) {
        List<Integer> others = IntStream.range(0, currencies.size())
                .filter(i -> i != wallet && currencies.get(i).equals(currencies.get(wallet))).boxed().toList();
        return others.isEmpty() ? wallet : others.get(random.nextInt(others.size()));
    }

    private int index() {
        return random.nextInt(1000);
    }

    private boolean chance(int percent) {
        return random.nextInt(100) < percent;
    }

    private long pick(long[] values) {
        return values[random.nextInt(values.length)];
    }
}
