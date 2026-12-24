package io.github.oct8hacker.ledger.posting;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.oct8hacker.ledger.idempotency.StoredResponse;
import io.github.oct8hacker.ledger.posting.LedgerModel.Action;
import io.github.oct8hacker.ledger.posting.LedgerSession.Kind;
import io.github.oct8hacker.ledger.posting.LedgerSession.Observed;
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
    @Tag("FR-3.1")
    void aRefusalWithoutAReasonIsReported() {
        // Wallet 0 holds 70 and wallet 1 holds 30. Transaction 0 is the deposit, transaction 1 the transfer.
        assertThatCode(() -> refuse(transfer(0, 1, 71), "INSUFFICIENT_FUNDS")).doesNotThrowAnyException();
        assertThatThrownBy(() -> refuse(transfer(0, 1, 70), "INSUFFICIENT_FUNDS")).hasMessageEndingWith(
                "wallet 0 INR started with 70 and the whole batch debited 0, so 70 was always there");
        for (String reason : List.of("WALLET_NOT_FOUND", "SAME_WALLET", "CURRENCY_MISMATCH", "REFERENCE_ID_REUSED",
                "TRANSFER_NOT_FOUND")) {
            assertThatThrownBy(() -> refuse(transfer(0, 1, 1), reason)).hasMessageStartingWith("[h: " + reason);
        }
        for (String reason : List.of("NOT_REVERSIBLE", "ALREADY_REVERSED", "TRANSFER_NOT_FOUND",
                "INSUFFICIENT_FUNDS")) {
            assertThatThrownBy(() -> refuse(new Operation.Reverse(Operation.Target.TRANSFER, 0), reason))
                    .hasMessageStartingWith("[h: " + reason);
        }
        assertThatCode(() -> check(new Operation.RetryNewKey(1), Kind.RESPONDED, 200, "replay",
                session.transactionId(1).toString())).doesNotThrowAnyException();
        assertThatThrownBy(() -> check(new Operation.RetryNewKey(1), Kind.RESPONDED, 200, "replay",
                session.transactionId(0).toString())).hasMessageStartingWith("[h: reference replay]");
    }

    @Test
    @Tag("FR-2.4")
    void aWrongAnswerForAKeyIsReported() {
        Operation same = new Operation.RetrySameKey(0);
        Operation changed = new Operation.SameKeyChangedAmount(0, 1);
        assertThatCode(() -> check(same, Kind.REPLAYED, 201, "posted", "x")).doesNotThrowAnyException();
        assertThatCode(() -> check(changed, Kind.PAYLOAD_MISMATCH, 0, null, null)).doesNotThrowAnyException();
        assertThatThrownBy(() -> check(changed, Kind.REPLAYED, 201, "posted", "x"))
                .hasMessageStartingWith("[h: same-key replay]");
        assertThatThrownBy(() -> check(same, Kind.PAYLOAD_MISMATCH, 0, null, null))
                .hasMessageStartingWith("[h: payload mismatch]");
        assertThatThrownBy(() -> check(same, Kind.IN_PROGRESS, 0, null, null))
                .hasMessageStartingWith("[h: key completed in the setup]");
        assertThatThrownBy(() -> refuse(same, "INSUFFICIENT_FUNDS"))
                .hasMessageStartingWith("[h: key completed in the setup]");

        Action first = model.resolve(transfer(0, 1, 71));
        Observed refused = observed(Kind.RESPONDED, 422, "rejected", "INSUFFICIENT_FUNDS");
        Observed waiting = observed(Kind.IN_PROGRESS, 0, null, null);
        assertThatCode(() -> refusals().check(List.of(first, first), List.of(waiting, refused)))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> refusals().check(List.of(first, first), List.of(refused, refused)))
                .hasMessageStartingWith("[h: one response per key]");
        assertThatThrownBy(() -> refusals().check(List.of(first), List.of(waiting)))
                .hasMessageStartingWith("[h: one response per key]");
    }

    private void refuse(Operation operation, String reason) {
        check(operation, Kind.RESPONDED, 422, "rejected", reason);
    }

    /** Gives the refusal check one operation with a made-up result. Nothing is sent to the ledger. */
    private void check(Operation operation, Kind kind, int status, String outcome, String value) {
        refusals().check(List.of(model.resolve(operation)), List.of(observed(kind, status, outcome, value)));
    }

    private RefusalChecker refusals() {
        return new RefusalChecker(model, session);
    }

    private static Observed observed(Kind kind, int status, String outcome, String value) {
        return new Observed(kind, outcome == null ? null : new StoredResponse(status, new byte[0], null), outcome,
                value);
    }

    private static Operation transfer(int source, int destination, long amount) {
        return new Operation.Transfer(source, destination, new Amount.Fixed(amount), Operation.NEW_REFERENCE);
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
