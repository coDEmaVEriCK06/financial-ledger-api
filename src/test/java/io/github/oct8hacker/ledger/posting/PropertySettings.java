package io.github.oct8hacker.ledger.posting;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.LongStream;

/**
 * How much the property tests run, and from which seed. Each run takes a new random base seed unless
 * {@code ledger.property.seed} is set, and case {@code i} uses the seed base + {@code i}.
 */
final class PropertySettings {

    static final int DEFAULT_SEQUENCES = 100;
    static final int DEFAULT_BATCHES = 25;

    /** Seeds that once found a bug. Both properties run them before the random ones, every time. */
    static final List<Long> REGRESSION_SEEDS = List.of();

    private static final String SEED = "ledger.property.seed";
    private static final String SEQUENCES = "ledger.property.sequences";
    private static final String BATCHES = "ledger.property.batches";

    /** One base seed for the whole test JVM. */
    private static final long BASE_SEED = System.getProperty(SEED) == null
            ? ThreadLocalRandom.current().nextLong(1L << 48) : Long.parseLong(System.getProperty(SEED));

    private PropertySettings() {
    }

    static long baseSeed() {
        return BASE_SEED;
    }

    static int sequences() {
        return count(SEQUENCES, DEFAULT_SEQUENCES);
    }

    static int batches() {
        return count(BATCHES, DEFAULT_BATCHES);
    }

    /** The regression seeds, then {@code count} seeds from the base seed. */
    static List<Long> seeds(int count) {
        return LongStream.concat(REGRESSION_SEEDS.stream().mapToLong(Long::longValue),
                LongStream.range(0, count).map(i -> BASE_SEED + i)).boxed().toList();
    }

    static String replaySequence(long seed) {
        return replay(LedgerSequentialPropertyTest.class, seed, SEQUENCES);
    }

    static String replayBatch(long seed) {
        return replay(LedgerConcurrentPropertyTest.class, seed, BATCHES);
    }

    private static String replay(Class<?> test, long seed, String count) {
        return "./mvnw test -Dtest=" + test.getSimpleName() + " -D" + SEED + "=" + seed + " -D" + count + "=1";
    }

    private static int count(String name, int fallback) {
        String value = System.getProperty(name);
        return value == null ? fallback : Integer.parseInt(value);
    }
}
