package io.github.oct8hacker.ledger.posting;

import java.util.concurrent.ExecutionException;

/** A check that failed while a property ran. The message starts with the name of the check. */
final class PropertyViolation extends AssertionError {

    PropertyViolation(String check, String detail) {
        this(check, detail, null);
    }

    PropertyViolation(String check, String detail, Throwable cause) {
        super("[" + check + "] " + detail, cause);
    }

    /** An exception and its root cause on one line, without the SQL and row details Spring adds. */
    static String summary(Throwable error) {
        if (error instanceof ExecutionException && error.getCause() != null) {
            return summary(error.getCause());
        }
        Throwable root = error;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return error.getClass().getSimpleName() + ": " + String.valueOf(root.getMessage()).lines().findFirst()
                .orElse("");
    }

    static void require(boolean holds, String check, String detail) {
        if (!holds) {
            throw new PropertyViolation(check, detail);
        }
    }
}
