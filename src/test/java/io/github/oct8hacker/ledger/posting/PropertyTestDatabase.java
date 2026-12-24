package io.github.oct8hacker.ledger.posting;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * The {@link ScratchDatabase} for the property tests. They need a ledger they can empty between sequences, so
 * they do not share the W3 database.
 */
final class PropertyTestDatabase {

    /** A wallet to create, with its owner. */
    record NewWallet(UUID id, UUID user, String currency) {
    }

    private static final ScratchDatabase DATABASE = new ScratchDatabase("ledger_property_");
    private static Connection owner;

    private PropertyTestDatabase() {
    }

    static void register(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", DATABASE::url);
    }

    static void ownerExecute(String sql) {
        DATABASE.ownerExecute(sql);
    }

    /** Back to the state right after the migrations, then the given wallets, in one owner transaction. */
    static synchronized void reset(List<NewWallet> wallets) {
        try {
            if (owner == null) {
                owner = DATABASE.ownerConnection();
                owner.setAutoCommit(false);
            }
            reset(owner);
            create(owner, wallets);
            owner.commit();
        } catch (SQLException ex) {
            throw new IllegalStateException("Could not reset the property test database (SQLState "
                    + ex.getSQLState() + ")", ex);
        }
    }

    /** Empties the ledger behind {@code connection}, after checking that it is this JVM's scratch database. */
    static void reset(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            try (ResultSet row = statement.executeQuery("SELECT current_database()")) {
                row.next();
                if (!DATABASE.name().equals(row.getString(1))) {
                    throw new IllegalStateException("Refusing to reset " + row.getString(1)
                            + ": it is not the property test database");
                }
            }
            statement.execute("DELETE FROM ledger_entries");
            statement.execute("DELETE FROM transactions");
            statement.execute("DELETE FROM idempotency_keys");
            statement.execute("DELETE FROM wallets");
            statement.execute("DELETE FROM accounts WHERE account_type = 'wallet'");
            statement.execute("DELETE FROM users");
            statement.execute("UPDATE accounts SET stored_balance = 0");
            statement.execute("UPDATE chain_head SET last_seq = 0, last_hash = decode(repeat('00', 32), 'hex')");
        }
    }

    private static void create(Connection connection, List<NewWallet> wallets) throws SQLException {
        try (PreparedStatement user = connection.prepareStatement(
                        "INSERT INTO users (id, created_at) VALUES (?, now())");
                PreparedStatement account = connection.prepareStatement(
                        "INSERT INTO accounts (id, account_type, currency) VALUES (?, 'wallet', ?)");
                PreparedStatement wallet = connection.prepareStatement(
                        "INSERT INTO wallets (account_id, currency, user_id) VALUES (?, ?, ?)")) {
            for (NewWallet row : wallets) {
                user.setObject(1, row.user());
                user.executeUpdate();
                account.setObject(1, row.id());
                account.setString(2, row.currency());
                account.executeUpdate();
                wallet.setObject(1, row.id());
                wallet.setString(2, row.currency());
                wallet.setObject(3, row.user());
                wallet.executeUpdate();
            }
        }
    }
}
