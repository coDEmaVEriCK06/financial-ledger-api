package io.github.oct8hacker.ledger.posting;

import io.github.oct8hacker.ledger.chain.CheckpointStore.Anchor;
import io.github.oct8hacker.ledger.posting.LedgerModel.Action;
import io.github.oct8hacker.ledger.posting.LedgerModel.Expected;
import io.github.oct8hacker.ledger.reconciliation.ReconciliationService;
import java.util.List;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** One Spring context, on {@link PropertyTestDatabase}, for all property tests that need the ledger. */
@SpringBootTest
@ActiveProfiles("test")
@Import(PostingFixtures.Renderer.class)
abstract class LedgerPropertyTestBase {

    @Autowired
    private KeyedPosting keyed;
    @Autowired
    private PostingService posting;
    @Autowired
    private ReconciliationService reconciliation;
    @Autowired
    private JdbcTemplate db;

    LedgerChecker checker;
    private PostingFixtures fixtures;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        PropertyTestDatabase.register(registry);
    }

    @BeforeEach
    void setUp() {
        fixtures = new PostingFixtures(keyed, db);
        checker = new LedgerChecker(db, reconciliation);
    }

    LedgerSession newSession(long seed, List<String> currencies) {
        return new LedgerSession(fixtures, posting, seed, currencies);
    }

    /**
     * Runs the steps one at a time, with checks a to e after every one, and tells {@code outcomes} what each one
     * did. Returns the checkpoints captured halfway.
     */
    List<Anchor> runInOrder(LedgerSession session, LedgerModel model, List<Operation> operations,
            BiConsumer<Action, Expected> outcomes) {
        List<Anchor> anchors = checker.captureAnchors();
        for (int i = 0; i < operations.size(); i++) {
            Action action = model.resolve(operations.get(i));
            Expected expected = model.decide(action);
            if (!(action instanceof Action.Nothing)) {
                LedgerSession.Observed observed;
                try {
                    observed = session.execute(action);
                } catch (RuntimeException ex) {
                    throw new PropertyViolation(LedgerSession.OUTCOME, "the model says "
                            + LedgerModel.describe(expected) + ", the ledger threw "
                            + PropertyViolation.summary(ex), ex);
                }
                session.verify(action, expected, observed, model);
                checker.checkBalances(model, session);
            }
            outcomes.accept(action, expected);
            if (i + 1 == (operations.size() + 1) / 2) {
                anchors = checker.captureAnchors();
            }
        }
        return anchors;
    }
}
