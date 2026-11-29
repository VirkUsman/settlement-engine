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
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ConcurrencyIT extends PostgresIT {

    private static final int THREADS = 32;

    private record Outcome(int ok, int insufficient) {
    }

    private Outcome hammer(List<UUID> ids, int perThread, String prefix, long maxAmount) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger insufficient = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < THREADS; t++) {
            int tid = t;
            futures.add(pool.submit(() -> {
                start.await();
                ThreadLocalRandom rnd = ThreadLocalRandom.current();
                for (int i = 0; i < perThread; i++) {
                    UUID from = ids.get(rnd.nextInt(ids.size()));
                    UUID to = ids.get(rnd.nextInt(ids.size()));
                    if (from.equals(to)) {
                        continue;
                    }
                    try {
                        ledger.transfer(prefix + tid + "-" + i, from, to, 1 + rnd.nextLong(maxAmount), "load");
                        ok.incrementAndGet();
                    } catch (LedgerException e) {
                        if (e.kind() != Kind.INSUFFICIENT_FUNDS) {
                            throw e;
                        }
                        insufficient.incrementAndGet();
                    }
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdown();
        return new Outcome(ok.get(), insufficient.get());
    }

    @Test
    void manyThreadsOnSharedAccountsConserveMoneyAndNeverGoNegative() throws Exception {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            ids.add(funded(1000));
        }
        long before = retry.retryCount();
        String prefix = "spread-" + UUID.randomUUID() + "-";
        Outcome o = hammer(ids, 150, prefix, 80);

        long total = ids.stream().mapToLong(this::balance).sum();
        assertThat(total).isEqualTo(20_000L);
        assertThat(ids).allSatisfy(id -> assertThat(balance(id)).isGreaterThanOrEqualTo(0));
        assertThat(entryCount(prefix)).isEqualTo(o.ok());
        assertThat(o.ok()).isGreaterThan(1000);
        assertThat(ledger.trialBalance().balanced()).isTrue();
        assertThat(ledger.trialBalance().mismatchedAccounts()).isZero();
        System.out.printf("spread: %d ok, %d insufficient, %d optimistic retries%n", o.ok(), o.insufficient(), retry.retryCount() - before);
    }

    @Test
    void twoHotAccountsUnderThirtyTwoThreadsStayExact() throws Exception {
        List<UUID> ids = List.of(funded(50_000), funded(50_000));
        String prefix = "hot-" + UUID.randomUUID() + "-";
        long before = retry.retryCount();
        Outcome o = hammer(ids, 60, prefix, 20);

        assertThat(ids.stream().mapToLong(this::balance).sum()).isEqualTo(100_000L);
        assertThat(entryCount(prefix)).isEqualTo(o.ok());
        assertThat(retry.retryCount() - before).isGreaterThan(0);
        assertThat(ledger.trialBalance().mismatchedAccounts()).isZero();
        System.out.printf("hot: %d ok, %d optimistic retries%n", o.ok(), retry.retryCount() - before);
    }

    @Test
    void drainingAnAccountFromManyThreadsNeverOverdraws() throws Exception {
        UUID source = funded(1000);
        UUID sink = funded(0);
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger ok = new AtomicInteger();
        List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < THREADS; t++) {
            int tid = t;
            fs.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < 10; i++) {
                    try {
                        ledger.transfer("drain-" + tid + "-" + i + "-" + source, source, sink, 7, "drain");
                        ok.incrementAndGet();
                    } catch (LedgerException e) {
                        if (e.kind() != Kind.INSUFFICIENT_FUNDS) {
                            throw e;
                        }
                    }
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : fs) {
            f.get();
        }
        pool.shutdown();
        // 1000 / 7 = 142 transfers fit, the rest must be refused.
        assertThat(ok.get()).isEqualTo(142);
        assertThat(balance(source)).isEqualTo(6);
        assertThat(balance(sink)).isEqualTo(994);
    }
}
