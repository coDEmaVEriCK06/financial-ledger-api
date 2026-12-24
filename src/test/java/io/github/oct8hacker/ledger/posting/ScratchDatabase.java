package io.github.oct8hacker.ledger.posting;

import io.github.oct8hacker.ledger.TestPostgres;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.ZoneOffset;
import java.util.TimeZone;
import java.util.UUID;

/**
 * An empty database for tests that really commit postings. It gets a name unique to this test JVM and is
 * created on first use; Flyway migrates it when a context starts on it, and only this JVM drops it.
 *
 * <p>It is created on the server {@link TestPostgres} provides, as the owner role {@code DB_USERNAME} /
 * {@code DB_PASSWORD}, with the same local-only defaults as {@code application.properties}.
 */
final class ScratchDatabase {

    private final String name;
    private String url;

    ScratchDatabase(String prefix) {
        name = prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    String name() {
        return name;
    }

    synchronized String url() {
        if (url == null) {
            // Same as FinancialLedgerApiApplication's static block, which may not have run yet: otherwise the
            // driver sends this machine's zone name, and PostgreSQL 18 rejects "Asia/Calcutta".
            TimeZone.setDefault(TimeZone.getTimeZone(ZoneOffset.UTC));
            String base = TestPostgres.jdbcUrl();
            execute(base, "CREATE DATABASE " + name);
            url = withDatabase(base, name);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> execute(base,
                    "DROP DATABASE IF EXISTS " + name + " WITH (FORCE)")));
        }
        return url;
    }

    /** A connection to this database as the owner role. The caller closes it. */
    Connection ownerConnection() throws SQLException {
        return connect(url());
    }

    /** Runs one statement on this database as the owner role. */
    void ownerExecute(String sql) {
        execute(url(), sql);
    }

    private static void execute(String url, String sql) {
        try (Connection owner = connect(url); Statement statement = owner.createStatement()) {
            statement.execute(sql);
        } catch (SQLException ex) {
            throw new IllegalStateException("Could not prepare the scratch test database (SQLState "
                    + ex.getSQLState() + ")", ex);
        }
    }

    private static Connection connect(String url) throws SQLException {
        return DriverManager.getConnection(url, setting("DB_USERNAME", "ledger"),
                setting("DB_PASSWORD", "ledger_local_only"));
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
