package io.github.oct8hacker.ledger.posting;

import static io.github.oct8hacker.ledger.posting.PropertyViolation.require;

import io.github.oct8hacker.ledger.posting.LedgerModel.Action;
import io.github.oct8hacker.ledger.posting.LedgerModel.Payload;
import io.github.oct8hacker.ledger.posting.LedgerModel.Transaction;
import io.github.oct8hacker.ledger.posting.LedgerModel.TransferPayload;
import io.github.oct8hacker.ledger.posting.LedgerSession.Kind;
import io.github.oct8hacker.ledger.posting.LedgerSession.Observed;
import io.github.oct8hacker.ledger.posting.PostingOutcome.Rejection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Check h, for a concurrent batch: every result that posted nothing must be justified. The order of the batch is
 * unknown, so each rule uses only what holds for every order. Create it just before the batch starts, and call
 * {@link #check} once the model has every new posting.
 */
final class RefusalChecker {

    private static final String SETUP_KEY = "h: key completed in the setup";
    private static final String ONE_RESPONSE = "h: one response per key";
    private static final String REPLAY = "h: same-key replay";
    private static final String MISMATCH = "h: payload mismatch";
    private static final String REFERENCE = "h: reference replay";

    private final LedgerModel model;
    private final LedgerSession session;
    private final Map<Integer, Payload> setupKeys;
    private final Map<String, Long> startBalances;
    private final int startTransactions;

    RefusalChecker(LedgerModel model, LedgerSession session) {
        this.model = model;
        this.session = session;
        setupKeys = model.completedKeys();
        startBalances = model.balances();
        startTransactions = model.transactions().size();
    }

    void check(List<Action> actions, List<Observed> results) {
        Map<Integer, Payload> completedBy = new HashMap<>(setupKeys);
        for (int i = 0; i < actions.size(); i++) {
            if (actions.get(i) instanceof Action.Keyed keyed && results.get(i).kind() == Kind.RESPONDED) {
                String text = describe(i, keyed) + " got a new response: " + results.get(i);
                require(!setupKeys.containsKey(keyed.key()), SETUP_KEY, text);
                require(completedBy.put(keyed.key(), keyed.payload()) == null, ONE_RESPONSE,
                        text + ", but the key already had one");
            }
        }
        for (int i = 0; i < actions.size(); i++) {
            Observed observed = results.get(i);
            if (actions.get(i) instanceof Action.Keyed keyed) {
                checkKey(describe(i, keyed), keyed, observed.kind(), completedBy.get(keyed.key()));
            }
            if (observed.kind() == Kind.RESPONDED && !observed.isNewPosting()) {
                checkResponse(describe(i, actions.get(i)), actions.get(i), observed);
            }
        }
    }

    private void checkKey(String text, Action.Keyed keyed, Kind kind, Payload completed) {
        require(completed != null, ONE_RESPONSE, text + ": no request with this key got a response");
        switch (kind) {
            case REPLAYED -> require(completed.equals(keyed.payload()), REPLAY,
                    text + " got a replay, but another payload completed the key");
            case PAYLOAD_MISMATCH -> require(!completed.equals(keyed.payload()), MISMATCH,
                    text + " got a mismatch, but the same payload completed the key");
            case IN_PROGRESS -> require(!setupKeys.containsKey(keyed.key()), SETUP_KEY,
                    text + " got IN_PROGRESS, but the key was completed before the batch");
            default -> {
                // A response is checked below, and an unavailable claim has already failed the batch.
            }
        }
    }

    private void checkResponse(String text, Action action, Observed observed) {
        if ("replay".equals(observed.outcome())) {
            Integer holder = action instanceof Action.Keyed keyed ? model.holder(keyed.payload().reference()) : null;
            require(holder != null && session.transactionId(holder).toString().equals(observed.value())
                    && model.transactions().get(holder).payload().equals(((Action.Keyed) action).payload()), REFERENCE,
                    text + " got a replay of " + observed.value() + ", but transaction " + holder
                            + " holds the reference");
            return;
        }
        Rejection reason = Rejection.valueOf(observed.value());
        String detail = reason == Rejection.INSUFFICIENT_FUNDS ? funds(action) : "that is not true of the request";
        require(isJustified(reason, action), "h: " + reason, text + " got " + reason + ", but " + detail);
    }

    private boolean isJustified(Rejection reason, Action action) {
        return switch (action) {
            case Action.Nothing nothing -> false;
            case Action.Reversal reversal -> {
                boolean unknown = reversal.transaction() == LedgerModel.UNKNOWN_TRANSACTION;
                yield switch (reason) {
                    case TRANSFER_NOT_FOUND -> unknown;
                    case NOT_REVERSIBLE -> !unknown
                            && !"transfer".equals(model.transactions().get(reversal.transaction()).type());
                    case ALREADY_REVERSED -> !unknown && model.isReversed(reversal.transaction());
                    case INSUFFICIENT_FUNDS -> !unknown && mayHaveLacked(debit(action), amount(action));
                    default -> false;
                };
            }
            case Action.Keyed keyed -> switch (reason) {
                case WALLET_NOT_FOUND -> model.hasUnknownWallet(keyed.payload());
                case REFERENCE_ID_REUSED -> {
                    Integer holder = model.holder(keyed.payload().reference());
                    yield holder != null && !model.transactions().get(holder).payload().equals(keyed.payload());
                }
                case SAME_WALLET -> keyed.payload() instanceof TransferPayload transfer
                        && transfer.source() == transfer.destination();
                case CURRENCY_MISMATCH -> keyed.payload() instanceof TransferPayload transfer
                        && !model.hasUnknownWallet(transfer) && !model.isOneCurrency(transfer);
                case INSUFFICIENT_FUNDS -> keyed.payload() instanceof TransferPayload
                        && mayHaveLacked(debit(action), amount(action));
                default -> false;
            };
        };
    }

    /**
     * Credits only add money, so the balance was never lower than the starting balance minus every debit of the
     * batch. If even that covers the amount, the money was there the whole time.
     */
    private boolean mayHaveLacked(String account, long amount) {
        return startBalances.get(account) - debited(account) < amount;
    }

    private long debited(String account) {
        return model.transactions().stream().skip(startTransactions)
                .filter(transaction -> transaction.debit().equals(account)).mapToLong(Transaction::amount).sum();
    }

    /** The account the action takes money from; for a reversal, the one the original transfer credited. */
    private String debit(Action action) {
        return switch (action) {
            case Action.Reversal reversal -> model.transactions().get(reversal.transaction()).credit();
            case Action.Keyed keyed -> model.wallet(((TransferPayload) keyed.payload()).source());
            case Action.Nothing nothing -> throw new IllegalArgumentException("Nothing was executed");
        };
    }

    private long amount(Action action) {
        return switch (action) {
            case Action.Reversal reversal -> model.transactions().get(reversal.transaction()).amount();
            case Action.Keyed keyed -> keyed.payload().amount();
            case Action.Nothing nothing -> throw new IllegalArgumentException("Nothing was executed");
        };
    }

    private String funds(Action action) {
        boolean takesMoney = action instanceof Action.Keyed keyed ? keyed.payload() instanceof TransferPayload
                : ((Action.Reversal) action).transaction() != LedgerModel.UNKNOWN_TRANSACTION;
        if (!takesMoney || !startBalances.containsKey(debit(action))) {
            return "it takes no money from a known wallet";
        }
        String account = debit(action);
        return account + " started with " + startBalances.get(account) + " and the whole batch debited "
                + debited(account) + ", so " + amount(action) + " was always there";
    }

    private String describe(int index, Action action) {
        return "operation " + (index + 1) + " (" + model.describe(action) + ")";
    }
}
