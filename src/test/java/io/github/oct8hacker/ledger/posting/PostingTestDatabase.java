package io.github.oct8hacker.ledger.posting;

import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * The {@link ScratchDatabase} for the W3 tests, which really commit postings. The other test classes assume an
 * empty ledger in {@code ledger_test} (their writes roll back), so W3 must not commit there.
 */
final class PostingTestDatabase {

    private static final ScratchDatabase DATABASE = new ScratchDatabase("ledger_w3_");

    private PostingTestDatabase() {
    }

    static void register(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", DATABASE::url);
    }

    /** Runs one statement as the owner role on the W3 scratch database, for tests that must break the setup. */
    static void ownerExecute(String sql) {
        DATABASE.ownerExecute(sql);
    }
}
