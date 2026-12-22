package io.github.oct8hacker.ledger.posting;

import io.github.oct8hacker.ledger.TestPostgres;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.ZoneOffset;
import java.util.TimeZone;
import java.util.UUID;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * A scratch database for the W3 tests, which really commit postings. The other test classes assume an empty
 * ledger in {@code ledger_test} (their writes roll back), so W3 must not commit there. The database gets a
 * name unique to this test JVM, Flyway migrates it when the context starts, and only this JVM drops it.
 *
 * <p>It is created on the server {@link TestPostgres} provides, as the owner role {@code DB_USERNAME} /
 * {@code DB_PASSWORD}, with the same local-only defaults as {@code application.properties}.
 */
final class PostingTestDatabase {

    private static final String NAME = "ledger_w3_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private static String url;

    private PostingTestDatabase() {
    }

    static void register(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", PostingTestDatabase::url);
    }

    private static synchronized String url() {
        if (url == null) {
            // Same as FinancialLedgerApiApplication's static block, which may not have run yet: otherwise the
            // driver sends this machine's zone name, and PostgreSQL 18 rejects "Asia/Calcutta".
            TimeZone.setDefault(TimeZone.getTimeZone(ZoneOffset.UTC));
            String base = TestPostgres.jdbcUrl();
            execute(base, "CREATE DATABASE " + NAME);
            url = withDatabase(base, NAME);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> execute(base,
                    "DROP DATABASE IF EXISTS " + NAME + " WITH (FORCE)")));
        }
        return url;
    }

    /** Runs one statement as the owner role on the W3 scratch database, for tests that must break the setup. */
    static void ownerExecute(String sql) {
        execute(url(), sql);
    }

    private static void execute(String base, String sql) {
        try (Connection owner = DriverManager.getConnection(base, setting("DB_USERNAME", "ledger"),
                setting("DB_PASSWORD", "ledger_local_only"));
                Statement statement = owner.createStatement()) {
            statement.execute(sql);
        } catch (SQLException ex) {
            throw new IllegalStateException("Could not prepare the W3 test database (SQLState "
                    + ex.getSQLState() + ")", ex);
        }
    }

    private static String setting(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String withDatabase(String base, String database) {
        int query = base.indexOf('?');
        String path = query < 0 ? base : base.substring(0, query);
        String parameters = query < 0 ? "" : base.substring(query);
        return path.substring(0, path.lastIndexOf('/') + 1) + database + parameters;
    }
}
