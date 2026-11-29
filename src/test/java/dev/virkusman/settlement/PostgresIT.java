package dev.virkusman.settlement;

import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

/** One real Postgres 16 for the whole test run, on a random host port. */
@SpringBootTest(properties = {"spring.datasource.hikari.maximum-pool-size=40"})
abstract class PostgresIT {

    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    static {
        PG.start();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", PG::getJdbcUrl);
        r.add("spring.datasource.username", PG::getUsername);
        r.add("spring.datasource.password", PG::getPassword);
    }

    @Autowired
    LedgerService ledger;
    @Autowired
    BatchService batches;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    OptimisticRetry retry;

    UUID account(boolean allowNegative) {
        return ledger.createAccount("T-" + UUID.randomUUID(), "test", "USD", Side.CREDIT, allowNegative).id();
    }

    /** Fund an account from a fresh issuer account that is allowed to go negative. */
    UUID funded(long amount) {
        UUID id = account(false);
        if (amount > 0) {
            UUID issuer = account(true);
            ledger.transfer("fund-" + UUID.randomUUID(), issuer, id, amount, "funding");
        }
        return id;
    }

    long balance(UUID id) {
        return ledger.getAccount(id).balance();
    }

    long entryCount(String keyPrefix) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM journal_entries WHERE idempotency_key LIKE ?", Long.class, keyPrefix + "%");
        return n == null ? 0 : n;
    }
}
