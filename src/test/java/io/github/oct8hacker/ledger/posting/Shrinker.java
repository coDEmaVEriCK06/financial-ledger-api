package io.github.oct8hacker.ledger.posting;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Makes a failing sequence shorter. It removes chunks (half, a quarter, down to single steps), then tries
 * smaller amounts, and repeats until nothing helps or the replay limit is reached. A change is kept only if the
 * sequence still fails.
 */
final class Shrinker<T> {

    /** The shortest failing sequence found, and how many replays that took. */
    record Result<T>(List<T> steps, int replays) {
    }

    private final Function<T, List<T>> smaller;
    private final Predicate<List<T>> stillFails;
    private final int maxReplays;
    private List<T> best;
    private int replays;

    private Shrinker(List<T> failing, Function<T, List<T>> smaller, Predicate<List<T>> stillFails, int maxReplays) {
        this.best = List.copyOf(failing);
        this.smaller = smaller;
        this.stillFails = stillFails;
        this.maxReplays = maxReplays;
    }

    static <T> Result<T> shrink(List<T> failing, Function<T, List<T>> smaller, Predicate<List<T>> stillFails,
            int maxReplays) {
        Shrinker<T> shrinker = new Shrinker<>(failing, smaller, stillFails, maxReplays);
        boolean progress = true;
        while (progress) {
            progress = shrinker.removeChunks() | shrinker.reduceAmounts();
        }
        return new Result<>(shrinker.best, shrinker.replays);
    }

    private boolean removeChunks() {
        boolean progress = false;
        for (int size = Math.max(1, best.size() / 2); size > 0; size /= 2) {
            int from = 0;
            while (from < best.size()) {
                List<T> candidate = new ArrayList<>(best);
                candidate.subList(from, Math.min(from + size, best.size())).clear();
                if (keepIfFailing(candidate)) {
                    progress = true;
                } else {
                    from += size;
                }
            }
        }
        return progress;
    }

    private boolean reduceAmounts() {
        boolean progress = false;
        for (int i = 0; i < best.size(); i++) {
            for (T step : smaller.apply(best.get(i))) {
                List<T> candidate = new ArrayList<>(best);
                candidate.set(i, step);
                if (keepIfFailing(candidate)) {
                    progress = true;
                    break;
                }
            }
        }
        return progress;
    }

    private boolean keepIfFailing(List<T> candidate) {
        if (replays == maxReplays) {
            return false;
        }
        replays++;
        if (!stillFails.test(List.copyOf(candidate))) {
            return false;
        }
        best = List.copyOf(candidate);
        return true;
    }
}
