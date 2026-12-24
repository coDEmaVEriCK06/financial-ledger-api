package io.github.oct8hacker.ledger.posting;

import io.github.oct8hacker.ledger.posting.PostingOutcome.Rejection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

/**
 * What the ledger should do, written from ADR-002 §3 and ADR-003 §4 and §6 and kept in memory. It never calls
 * production code to decide anything; {@link Rejection} is only the vocabulary for the reasons.
 *
 * <p>A step runs in two parts. {@link #resolve} turns indexes into a concrete {@link Action}; {@link #decide}
 * predicts the outcome and applies it. The concurrent property resolves a whole batch first, and then applies
 * only what the ledger says it posted ({@link #post}).
 */
final class LedgerModel {

    /** A transaction index for an ID that does not exist. */
    static final int UNKNOWN_TRANSACTION = -1;

    /** The part of a request that its fingerprint covers (ADR-003 §2). References are numbers here. */
    sealed interface Payload {
        long amount();

        int reference();

        Payload withAmount(long changed);
    }

    record DepositPayload(int wallet, long amount, int reference) implements Payload {
        @Override
        public Payload withAmount(long changed) {
            return new DepositPayload(wallet, changed, reference);
        }
    }

    record TransferPayload(int source, int destination, long amount, int reference) implements Payload {
        @Override
        public Payload withAmount(long changed) {
            return new TransferPayload(source, destination, changed, reference);
        }
    }

    /** A step with every index resolved, ready to send to the ledger. */
    sealed interface Action {
        record Keyed(int key, Payload payload) implements Action {
        }

        record Reversal(int transaction) implements Action {
        }

        record Nothing() implements Action {
        }
    }

    /** The predicted outcome of one action. */
    sealed interface Expected {
        record Posted(int transaction) implements Expected {
        }

        record ReferenceReplay(int transaction) implements Expected {
        }

        record SameKeyReplay(int key) implements Expected {
        }

        record PayloadMismatch() implements Expected {
        }

        record Rejected(Rejection reason) implements Expected {
        }

        record Nothing() implements Expected {
        }
    }

    /** A committed transaction. {@code payload} is null for a reversal, {@code original} -1 for the others. */
    record Transaction(String type, String debit, String credit, long amount, Payload payload, int original) {
    }

    private final List<String> currencies;
    private final Map<String, Long> balances = new LinkedHashMap<>();
    private final List<Transaction> transactions = new ArrayList<>();
    private final Map<Integer, Integer> transactionByReference = new HashMap<>();
    private final Map<Integer, Integer> reversalByTransfer = new HashMap<>();
    private final Map<Integer, Payload> completedKeys = new HashMap<>();
    /** Every request sent with a key of its own, so later steps can refer to it. */
    private final List<Action.Keyed> requests = new ArrayList<>();
    private int nextReference;

    LedgerModel(List<String> currencies) {
        this.currencies = List.copyOf(currencies);
        for (int i = 0; i < currencies.size(); i++) {
            balances.put(wallet(i), 0L);
        }
        balances.put(funding("INR"), 0L);
        balances.put(funding("USD"), 0L);
    }

    /** The account name of a wallet, used as its identity in the model and in failure messages. */
    String wallet(int index) {
        return index == Operation.UNKNOWN_WALLET ? "unknown wallet" : "wallet " + index + " " + currencies.get(index);
    }

    static String funding(String currency) {
        return "funding " + currency;
    }

    /** Every account and its balance: credits minus debits. */
    Map<String, Long> balances() {
        return Map.copyOf(balances);
    }

    int walletCount() {
        return currencies.size();
    }

    List<Transaction> transactions() {
        return List.copyOf(transactions);
    }

    /** The payload that completed each key so far. */
    Map<Integer, Payload> completedKeys() {
        return Map.copyOf(completedKeys);
    }

    /** The transaction that holds a reference, or null. */
    Integer holder(int reference) {
        return transactionByReference.get(reference);
    }

    boolean isReversed(int transaction) {
        return reversalByTransfer.containsKey(transaction);
    }

    boolean hasUnknownWallet(Payload payload) {
        return switch (payload) {
            case DepositPayload deposit -> isUnknown(deposit.wallet());
            case TransferPayload transfer -> isUnknown(transfer.source()) || isUnknown(transfer.destination());
        };
    }

    /** Whether both wallets of a transfer, which must exist, have the same currency. */
    boolean isOneCurrency(TransferPayload transfer) {
        return currencies.get(transfer.source()).equals(currencies.get(transfer.destination()));
    }

    /** Resolves a step against the current state, without deciding its outcome. */
    Action resolve(Operation operation) {
        return switch (operation) {
            case Operation.Deposit deposit -> hasNoReference(deposit.reference()) ? new Action.Nothing()
                    : request(new DepositPayload(walletIndex(deposit.wallet()), deposit.amount(),
                            reference(deposit.reference())));
            case Operation.Transfer transfer -> hasNoReference(transfer.reference()) ? new Action.Nothing()
                    : request(new TransferPayload(walletIndex(transfer.source()), walletIndex(transfer.destination()),
                            amount(transfer.amount(), walletIndex(transfer.source())),
                            reference(transfer.reference())));
            case Operation.Reverse reverse -> reversal(reverse);
            case Operation.RetrySameKey retry -> requests.isEmpty() ? new Action.Nothing() : earlier(retry.request());
            case Operation.RetryNewKey retry -> requests.isEmpty() ? new Action.Nothing()
                    : request(earlier(retry.request()).payload());
            case Operation.SameKeyChangedAmount changed -> requests.isEmpty() ? new Action.Nothing()
                    : new Action.Keyed(earlier(changed.request()).key(), changedPayload(changed.request(),
                            changed.extra()));
            case Operation.SameReferenceChangedAmount changed -> requests.isEmpty() ? new Action.Nothing()
                    : request(changedPayload(changed.request(), changed.extra()));
        };
    }

    /** Predicts the outcome of the action, as the only request running, and applies it. */
    Expected decide(Action action) {
        return switch (action) {
            case Action.Nothing nothing -> new Expected.Nothing();
            case Action.Reversal reversal -> decideReversal(reversal);
            case Action.Keyed keyed -> {
                Payload completed = completedKeys.get(keyed.key());
                if (completed != null) {
                    yield completed.equals(keyed.payload()) ? new Expected.SameKeyReplay(keyed.key())
                            : new Expected.PayloadMismatch();
                }
                // Rejections and reference replays complete the key as well (ADR-003 §4 step 5, §6).
                completedKeys.put(keyed.key(), keyed.payload());
                yield decidePayload(keyed);
            }
        };
    }

    private Expected decidePayload(Action.Keyed keyed) {
        if (hasUnknownWallet(keyed.payload())) {
            return new Expected.Rejected(Rejection.WALLET_NOT_FOUND);
        }
        // ADR-002 §3: the accounts are locked first (404), then the reference decides, then the business rules.
        Integer existing = transactionByReference.get(keyed.payload().reference());
        if (existing != null) {
            return transactions.get(existing).payload().equals(keyed.payload())
                    ? new Expected.ReferenceReplay(existing) : new Expected.Rejected(Rejection.REFERENCE_ID_REUSED);
        }
        if (keyed.payload() instanceof TransferPayload transfer) {
            if (transfer.source() == transfer.destination()) {
                return new Expected.Rejected(Rejection.SAME_WALLET);
            }
            if (!isOneCurrency(transfer)) {
                return new Expected.Rejected(Rejection.CURRENCY_MISMATCH);
            }
            if (balances.get(wallet(transfer.source())) < transfer.amount()) {
                return new Expected.Rejected(Rejection.INSUFFICIENT_FUNDS);
            }
        }
        return new Expected.Posted(post(keyed));
    }

    private Expected decideReversal(Action.Reversal reversal) {
        if (reversal.transaction() == UNKNOWN_TRANSACTION) {
            return new Expected.Rejected(Rejection.TRANSFER_NOT_FOUND);
        }
        Transaction original = transactions.get(reversal.transaction());
        if (!"transfer".equals(original.type())) {
            return new Expected.Rejected(Rejection.NOT_REVERSIBLE);
        }
        if (isReversed(reversal.transaction())) {
            return new Expected.Rejected(Rejection.ALREADY_REVERSED);
        }
        if (balances.get(original.credit()) < original.amount()) {
            return new Expected.Rejected(Rejection.INSUFFICIENT_FUNDS);
        }
        return new Expected.Posted(post(reversal));
    }

    /** Applies the effect of an action that posted, without checking any rule. Returns the transaction index. */
    int post(Action action) {
        Transaction transaction = switch (action) {
            case Action.Nothing nothing -> throw new IllegalArgumentException("Nothing to post");
            case Action.Reversal reversal -> {
                Transaction original = transactions.get(reversal.transaction());
                reversalByTransfer.put(reversal.transaction(), transactions.size());
                yield new Transaction("reversal", original.credit(), original.debit(), original.amount(), null,
                        reversal.transaction());
            }
            case Action.Keyed keyed -> {
                transactionByReference.put(keyed.payload().reference(), transactions.size());
                yield switch (keyed.payload()) {
                    case DepositPayload deposit -> new Transaction("deposit",
                            funding(currencies.get(deposit.wallet())), wallet(deposit.wallet()), deposit.amount(),
                            deposit, -1);
                    case TransferPayload transfer -> new Transaction("transfer", wallet(transfer.source()),
                            wallet(transfer.destination()), transfer.amount(), transfer, -1);
                };
            }
        };
        balances.merge(transaction.debit(), -transaction.amount(), Long::sum);
        balances.merge(transaction.credit(), transaction.amount(), Long::sum);
        transactions.add(transaction);
        return transactions.size() - 1;
    }

    /** The steps with their indexes resolved and the predicted outcomes, one line each, for failure messages. */
    static List<String> describe(List<String> currencies, List<Operation> operations) {
        LedgerModel model = new LedgerModel(currencies);
        List<String> lines = new ArrayList<>();
        for (Operation operation : operations) {
            Action action = model.resolve(operation);
            String name = operation.getClass().getSimpleName();
            lines.add(name + ": " + model.describe(action) + " -> expected " + describe(model.decide(action)));
        }
        return lines;
    }

    String describe(Action action) {
        return switch (action) {
            case Action.Nothing nothing -> "nothing to refer to";
            case Action.Reversal reversal -> reversal.transaction() == UNKNOWN_TRANSACTION ? "reverse an unknown ID"
                    : "reverse transaction " + reversal.transaction() + " (" + describe(
                            transactions.get(reversal.transaction())) + ")";
            case Action.Keyed keyed -> (keyed.payload() instanceof TransferPayload transfer
                    ? "transfer " + transfer.amount() + " from " + wallet(transfer.source()) + " to "
                            + wallet(transfer.destination())
                    : "deposit " + keyed.payload().amount() + " to "
                            + wallet(((DepositPayload) keyed.payload()).wallet()))
                    + ", key " + keyed.key() + ", reference " + keyed.payload().reference();
        };
    }

    private static String describe(Transaction transaction) {
        return transaction.type() + " of " + transaction.amount() + " from " + transaction.debit() + " to "
                + transaction.credit();
    }

    static String describe(Expected expected) {
        return switch (expected) {
            case Expected.Nothing nothing -> "nothing";
            case Expected.Posted posted -> "posted as transaction " + posted.transaction();
            case Expected.ReferenceReplay replay -> "reference replay of transaction " + replay.transaction();
            case Expected.SameKeyReplay replay -> "same-key replay of key " + replay.key();
            case Expected.PayloadMismatch mismatch -> "payload mismatch";
            case Expected.Rejected rejected -> rejected.reason().name();
        };
    }

    private Action reversal(Operation.Reverse reverse) {
        if (reverse.target() == Operation.Target.UNKNOWN) {
            return new Action.Reversal(UNKNOWN_TRANSACTION);
        }
        List<Integer> candidates = IntStream.range(0, transactions.size()).filter(i -> switch (reverse.target()) {
            case TRANSFER -> isType(i, "transfer") && !reversalByTransfer.containsKey(i);
            case REVERSED_TRANSFER -> reversalByTransfer.containsKey(i);
            case DEPOSIT -> isType(i, "deposit");
            case REVERSAL -> isType(i, "reversal");
            case UNKNOWN -> false;
        }).boxed().toList();
        return candidates.isEmpty() ? new Action.Nothing()
                : new Action.Reversal(candidates.get(Math.floorMod(reverse.index(), candidates.size())));
    }

    private boolean isType(int transaction, String type) {
        return type.equals(transactions.get(transaction).type());
    }

    private Action.Keyed request(Payload payload) {
        Action.Keyed keyed = new Action.Keyed(requests.size(), payload);
        requests.add(keyed);
        return keyed;
    }

    private Action.Keyed earlier(int request) {
        return requests.get(Math.floorMod(request, requests.size()));
    }

    private Payload changedPayload(int request, long extra) {
        Payload payload = earlier(request).payload();
        return payload.withAmount(payload.amount() + extra);
    }

    private boolean hasNoReference(int reference) {
        return reference != Operation.NEW_REFERENCE && requests.isEmpty();
    }

    private int reference(int reference) {
        return reference == Operation.NEW_REFERENCE ? nextReference++ : earlier(reference).payload().reference();
    }

    private int walletIndex(int wallet) {
        return isUnknown(wallet) ? wallet : Math.floorMod(wallet, currencies.size());
    }

    private static boolean isUnknown(int wallet) {
        return wallet == Operation.UNKNOWN_WALLET;
    }

    private long amount(Operation.Amount amount, int source) {
        long balance = isUnknown(source) ? 0 : balances.get(wallet(source));
        return switch (amount) {
            case Operation.Amount.Fixed fixed -> fixed.value();
            case Operation.Amount.SourceBalance exact -> Math.max(1, balance);
            case Operation.Amount.SourceBalancePlusOne more -> balance + 1;
        };
    }
}
