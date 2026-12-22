package io.github.oct8hacker.ledger;

import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The PostgreSQL 18 server for this test JVM (TQ-5). By default Testcontainers starts one throwaway container on
 * first use. Setting {@code TEST_DB_URL} uses that database instead and starts nothing.
 *
 * <p>Either way the owner role is {@code DB_USERNAME} / {@code DB_PASSWORD}, with the same local-only defaults as
 * {@code application.properties}.
 */
public final class TestPostgres {

    private static final String DATABASE = "ledger_test";
    private static PostgreSQLContainer container;

    private TestPostgres() {
    }

    /** The JDBC URL of the {@code ledger_test} database. Testcontainers removes the container when the JVM ends. */
    public static synchronized String jdbcUrl() {
        String external = System.getenv("TEST_DB_URL");
        if (external != null && !external.isBlank()) {
            return external;
        }
        if (container == null) {
            PostgreSQLContainer starting = new PostgreSQLContainer("postgres:18")
                    .withDatabaseName(DATABASE)
                    .withUsername(setting("DB_USERNAME", "ledger"))
                    .withPassword(setting("DB_PASSWORD", "ledger_local_only"));
            starting.start();
            container = starting;
        }
        // Not container.getJdbcUrl(): that one adds a query parameter.
        return "jdbc:postgresql://" + container.getHost() + ":"
                + container.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT) + "/" + DATABASE;
    }

    private static String setting(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
