package io.github.oct8hacker.ledger;

import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Profiles;

/**
 * Gives contexts with the "test" profile the test database's URL as {@code ledger.test.db-url}, which
 * {@code application-test.properties} reads. Contexts without that profile never start a container.
 *
 * <p>It must not set {@code spring.datasource.url}: that would override the scratch database the posting tests
 * choose with {@code @DynamicPropertySource}, and they would commit into {@code ledger_test}.
 */
public class TestDatabaseUrl implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        if (context.getEnvironment().acceptsProfiles(Profiles.of("test"))) {
            TestPropertyValues.of("ledger.test.db-url=" + TestPostgres.jdbcUrl()).applyTo(context);
        }
    }
}
