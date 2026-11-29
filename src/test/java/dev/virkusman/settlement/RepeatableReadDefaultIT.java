package dev.virkusman.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import dev.virkusman.settlement.Views.PostResult;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/**
 * The idempotency path inserts the entry row with ON CONFLICT DO NOTHING and, when it loses, reads the winner's
 * row. That read only sees the winner under READ COMMITTED, where each statement takes a new snapshot. Before
 * the fix the service took whatever isolation the connection had, so a database or pool configured for
 * REPEATABLE READ turned the losers of a same-key race into errors instead of replays.
 */
@TestPropertySource(properties = "spring.datasource.hikari.connection-init-sql="
        + "SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL REPEATABLE READ")
class RepeatableReadDefaultIT extends PostgresIT {

    @Test
    void sameKeyRaceStillReplaysWhenConnectionsDefaultToRepeatableRead() throws Exception {
        String level = jdbc.queryForObject("SHOW transaction_isolation", String.class);
        assertThat(level).isEqualTo("repeatable read");

        UUID a = funded(1000);
        UUID b = funded(0);
        String key = "rr-" + UUID.randomUUID();
        int n = 16;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<PostResult>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            fs.add(pool.submit(() -> {
                start.await();
                return ledger.transfer(key, a, b, 100, "once");
            }));
        }
        start.countDown();
        Set<UUID> ids = new HashSet<>();
        int fresh = 0;
        for (Future<PostResult> f : fs) {
            PostResult r = f.get();
            ids.add(r.entry().id());
            if (!r.replayed()) {
                fresh++;
            }
        }
        pool.shutdown();
        assertThat(ids).hasSize(1);
        assertThat(fresh).isEqualTo(1);
        assertThat(balance(a)).isEqualTo(900);
        assertThat(balance(b)).isEqualTo(100);
    }
}
