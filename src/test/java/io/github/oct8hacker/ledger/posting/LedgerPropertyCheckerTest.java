package io.github.oct8hacker.ledger.posting;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.oct8hacker.ledger.posting.Operation.Amount;
import java.sql.Connection;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The property checks themselves: they accept a correct ledger and notice one that was changed underneath. */
@Tag("FR-5")
class LedgerPropertyCheckerTest extends LedgerPropertyTestBase {

    private static final List<String> WALLETS = List.of("INR", "INR", "USD");

    private LedgerModel model;
    private LedgerSession session;

    @BeforeEach
    void aCorrectLedger() {
        model = new LedgerModel(WALLETS);
        session = newSession(1, WALLETS);
        runInOrder(session, model, List.of(new Operation.Deposit(0, 100, Operation.NEW_REFERENCE),
                new Operation.Transfer(0, 1, new Amount.Fixed(30), Operation.NEW_REFERENCE)),
                (action, expected) -> { });
        assertThatCode(() -> checker.checkLedger(model, session, checker.captureAnchors()))
                .doesNotThrowAnyException();
    }

    @Test
    void aStoredBalanceThatIsOffByOneIsReported() {
        PropertyTestDatabase.ownerExecute("UPDATE accounts SET stored_balance = stored_balance + 1 WHERE id = '"
                + session.account("wallet 1 INR") + "'");

        assertThatThrownBy(() -> checker.checkBalances(model, session)).isInstanceOf(PropertyViolation.class)
                .hasMessage("[c: stored balances] wallet 1 INR has the stored balance 31, the model says 30");
    }

    @Test
    void aChangedLedgerEntryIsReported() {
        PropertyTestDatabase.ownerExecute("UPDATE ledger_entries SET amount = amount + 1 WHERE account_id = '"
                + session.account("wallet 1 INR") + "'");

        assertThatThrownBy(() -> checker.checkLedger(model, session, checker.captureAnchors()))
                .isInstanceOf(PropertyViolation.class)
                .hasMessage("[f: ledger entries] wallet 1 INR has entries that sum to 31, the model says 30");
        assertThatThrownBy(() -> checker.reconcile(checker.captureAnchors())).isInstanceOf(PropertyViolation.class)
                .hasMessageStartingWith("[g: reconciliation] mismatch");
    }

    @Test
    void theResetRefusesAnyOtherDatabase() throws Exception {
        ScratchDatabase other = new ScratchDatabase("ledger_other_");
        try (Connection connection = other.ownerConnection()) {
            assertThatThrownBy(() -> PropertyTestDatabase.reset(connection)).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Refusing to reset " + other.name() + ": it is not the property test database");
        }
    }
}
