package io.github.oct8hacker.ledger.posting;

import static io.github.oct8hacker.ledger.posting.PropertyViolation.require;

import io.github.oct8hacker.ledger.idempotency.ClaimResult;
import io.github.oct8hacker.ledger.idempotency.IdempotencyKey;
import io.github.oct8hacker.ledger.idempotency.StoredResponse;
import io.github.oct8hacker.ledger.posting.LedgerModel.Action;
import io.github.oct8hacker.ledger.posting.LedgerModel.DepositPayload;
import io.github.oct8hacker.ledger.posting.LedgerModel.Expected;
import io.github.oct8hacker.ledger.posting.LedgerModel.TransferPayload;
import io.github.oct8hacker.ledger.posting.PostingOutcome.Rejection;
import io.github.oct8hacker.ledger.posting.PropertyTestDatabase.NewWallet;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One case on a freshly reset ledger: it turns the model's numbers into real IDs, sends actions through
 * {@link KeyedPosting} and {@link PostingService}, and compares each outcome with the prediction. All IDs come
 * from the seed, except the transaction IDs that the ledger chooses.
 */
final class LedgerSession {

    static final String OUTCOME = "a: outcome";
    static final String REPLAY = "b: same-key replay";

    /** How a request ended, before looking at the response. */
    enum Kind {
        RESPONDED, REPLAYED, PAYLOAD_MISMATCH, IN_PROGRESS, UNAVAILABLE
    }

    /** What the ledger answered. {@code outcome} and {@code value} come from the test renderer's body. */
    record Observed(Kind kind, StoredResponse response, String outcome, String value) {

        boolean isNewPosting() {
            return kind == Kind.RESPONDED && response.status() == 201;
        }

        @Override
        public String toString() {
            return kind + (response == null ? "" : " " + response.status() + " " + outcome + " " + value);
        }
    }

    private static final Pattern BODY = Pattern.compile("\\{\"outcome\":\"(\\w+)\",\"value\":\"([\\w-]+)\"}");

    private final PostingFixtures fixtures;
    private final PostingService posting;
    private final long seed;
    private final Map<String, UUID> accounts = new HashMap<>();
    /** The IDs of the model's transactions, by index. */
    private final List<UUID> transactions = new ArrayList<>();
    /** The first response each key got. */
    private final Map<Integer, StoredResponse> firstResponses = new HashMap<>();

    /** Resets the database and creates the wallets. */
    LedgerSession(PostingFixtures fixtures, PostingService posting, long seed, List<String> currencies) {
        this.fixtures = fixtures;
        this.posting = posting;
        this.seed = seed;
        LedgerModel names = new LedgerModel(currencies);
        List<NewWallet> wallets = new ArrayList<>();
        for (int i = 0; i < currencies.size(); i++) {
            UUID wallet = id("wallet", i);
            wallets.add(new NewWallet(wallet, id("user", i), currencies.get(i)));
            accounts.put(names.wallet(i), wallet);
        }
        PropertyTestDatabase.reset(wallets);
        for (String currency : List.of("INR", "USD")) {
            accounts.put(LedgerModel.funding(currency), fixtures.fundingAccount(currency));
        }
    }

    UUID account(String name) {
        return accounts.get(name);
    }

    /** The ID the ledger gave the model's transaction. */
    UUID transactionId(int transaction) {
        return transactions.get(transaction);
    }

    /** Sends one action. Safe to call from several threads: it changes nothing in this object. */
    Observed execute(Action action) {
        return switch (action) {
            case Action.Nothing nothing -> throw new IllegalArgumentException("Nothing to execute");
            case Action.Reversal reversal -> {
                UUID transfer = reversal.transaction() == LedgerModel.UNKNOWN_TRANSACTION
                        ? id("unknown-transaction", 0) : transactions.get(reversal.transaction());
                yield responded(posting.reverse(new ReversalCommand(transfer), new AttemptTracker()));
            }
            case Action.Keyed keyed -> observe(send(keyed));
        };
    }

    private PostingResult send(Action.Keyed keyed) {
        IdempotencyKey key = IdempotencyKey.parse(id("key", keyed.key()).toString());
        String reference = "property-" + seed + "-" + keyed.payload().reference();
        return switch (keyed.payload()) {
            case DepositPayload deposit -> fixtures.deposit(key, wallet(deposit.wallet()), deposit.amount(), reference);
            case TransferPayload transfer -> fixtures.transfer(key, wallet(transfer.source()),
                    wallet(transfer.destination()), transfer.amount(), reference);
        };
    }

    private static Observed observe(PostingResult result) {
        return switch (result) {
            case PostingResult.Responded responded -> responded(responded.response());
            case PostingResult.NotClaimed notClaimed -> switch (notClaimed.result()) {
                case ClaimResult.Replay replay -> parse(Kind.REPLAYED, replay.response());
                case ClaimResult.PayloadMismatch mismatch -> new Observed(Kind.PAYLOAD_MISMATCH, null, null, null);
                case ClaimResult.InProgress inProgress -> new Observed(Kind.IN_PROGRESS, null, null, null);
                case ClaimResult.Unavailable unavailable -> new Observed(Kind.UNAVAILABLE, null, null, null);
                case ClaimResult.Claimed claimed -> throw new IllegalStateException("A claim is not a result");
            };
        };
    }

    private static Observed responded(StoredResponse response) {
        return parse(Kind.RESPONDED, response);
    }

    private static Observed parse(Kind kind, StoredResponse response) {
        Matcher body = BODY.matcher(new String(response.body(), StandardCharsets.UTF_8));
        require(body.matches(), OUTCOME, "unexpected response body");
        return new Observed(kind, response, body.group(1), body.group(2));
    }

    /** Checks a and b for an action whose outcome is known, and remembers a new transaction or response. */
    void verify(Action action, Expected expected, Observed observed, LedgerModel model) {
        switch (expected) {
            case Expected.Nothing nothing -> throw new IllegalArgumentException("Nothing to verify");
            case Expected.Posted posted -> recordPosting(posted.transaction(), observed, model);
            case Expected.ReferenceReplay replay -> matches(expected, observed, 200, "replay",
                    transactions.get(replay.transaction()).toString(), null);
            case Expected.Rejected rejected -> matches(expected, observed, status(rejected.reason()), "rejected",
                    rejected.reason().name(), null);
            case Expected.PayloadMismatch mismatch -> require(observed.kind() == Kind.PAYLOAD_MISMATCH, OUTCOME,
                    difference(expected, observed));
            case Expected.SameKeyReplay replay -> {
                require(observed.kind() == Kind.REPLAYED, OUTCOME, difference(expected, observed));
                requireSameBytes(replay.key(), observed);
            }
        }
        if (action instanceof Action.Keyed keyed && observed.kind() == Kind.RESPONDED) {
            firstResponses.put(keyed.key(), observed.response());
        }
    }

    /** A new 201 for the model's next transaction: remembers its ID. */
    void recordPosting(int transaction, Observed observed, LedgerModel model) {
        String location = "transfer".equals(model.transactions().get(transaction).type())
                ? "/v1/transfers/" + observed.value() : null;
        matches(new Expected.Posted(transaction), observed, 201, "posted", observed.value(), location);
        transactions.add(UUID.fromString(observed.value()));
    }

    /** Check b: a replay has the status, body bytes and location of the key's first response. */
    void requireSameBytes(int key, Observed observed) {
        StoredResponse first = firstResponses.get(key);
        StoredResponse replayed = observed.response();
        require(first != null && first.status() == replayed.status() && Arrays.equals(first.body(), replayed.body())
                && Objects.equals(first.location(), replayed.location()), REPLAY,
                "key " + key + " got " + observed + ", which is not its first response");
    }

    void rememberFirstResponse(int key, StoredResponse response) {
        firstResponses.put(key, response);
    }

    private static void matches(Expected expected, Observed observed, int status, String outcome, String value,
            String location) {
        require(observed.kind() == Kind.RESPONDED && observed.response().status() == status
                && outcome.equals(observed.outcome()) && value.equals(observed.value())
                && Objects.equals(location, observed.response().location()), OUTCOME,
                difference(expected, observed));
    }

    private static String difference(Expected expected, Observed observed) {
        return "the model says " + LedgerModel.describe(expected) + ", the ledger answered " + observed;
    }

    /** The status ADR-002 §3 gives each rejection: 404 for something that does not exist, 422 for a rule. */
    static int status(Rejection reason) {
        return switch (reason) {
            case WALLET_NOT_FOUND, FUNDING_ACCOUNT_NOT_FOUND, TRANSFER_NOT_FOUND -> 404;
            case INSUFFICIENT_FUNDS, CURRENCY_MISMATCH, SAME_WALLET, REFERENCE_ID_REUSED, NOT_REVERSIBLE,
                    ALREADY_REVERSED -> 422;
        };
    }

    private UUID wallet(int index) {
        return id(index == Operation.UNKNOWN_WALLET ? "unknown-wallet" : "wallet", index);
    }

    private UUID id(String kind, int number) {
        return UUID.nameUUIDFromBytes((seed + "/" + kind + "/" + number).getBytes(StandardCharsets.UTF_8));
    }
}
