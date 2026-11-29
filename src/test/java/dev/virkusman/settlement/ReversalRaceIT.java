package dev.virkusman.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import dev.virkusman.settlement.LedgerException.Kind;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** Many callers reverse the same entry at once, each with its own key. Exactly one reversal may land. */
class ReversalRaceIT extends PostgresIT {

    @Test
    void concurrentReversalsWithDifferentKeysReverseOnce() throws Exception {
        UUID a = funded(1000);
        UUID b = funded(0);
        UUID entry = ledger.transfer("orig-" + UUID.randomUUID(), a, b, 300, "to reverse").entry().id();
        int n = 12;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int id = i;
            fs.add(pool.submit(() -> {
                start.await();
                try {
                    ledger.reverse(entry, "rev-" + id + "-" + entry, null);
                    return "ok";
                } catch (LedgerException e) {
                    return e.kind().name();
                }
            }));
        }
        start.countDown();
        int ok = 0;
        int already = 0;
        for (Future<String> f : fs) {
            String r = f.get();
            if (r.equals("ok")) {
                ok++;
            } else if (r.equals(Kind.ALREADY_REVERSED.name())) {
                already++;
            }
        }
        pool.shutdown();
        assertThat(ok).isEqualTo(1);
        assertThat(already).isEqualTo(n - 1);
        assertThat(balance(a)).isEqualTo(1000);
        assertThat(balance(b)).isZero();
        assertThat(ledger.trialBalance().mismatchedAccounts()).isZero();
    }
}
