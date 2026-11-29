package dev.virkusman.settlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.virkusman.settlement.LedgerException.Kind;
import dev.virkusman.settlement.Netting.Obligation;
import dev.virkusman.settlement.Views.BatchView;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class BatchIT extends PostgresIT {

    @Test
    void settlesNetPositionsInOneEntry() {
        UUID a = funded(1000);
        UUID b = funded(1000);
        UUID c = funded(1000);
        BatchView batch = batches.create("USD", List.of(
                new Obligation(a, b, 100), new Obligation(b, c, 60), new Obligation(c, a, 30), new Obligation(b, a, 10)));
        BatchView settled = batches.settle(batch.id());

        assertThat(settled.status()).isEqualTo("SETTLED");
        // a: -100 +30 +10 = -60, b: +100 -60 -10 = +30, c: +60 -30 = +30
        assertThat(balance(a)).isEqualTo(940);
        assertThat(balance(b)).isEqualTo(1030);
        assertThat(balance(c)).isEqualTo(1030);
        assertThat(ledger.findEntry(settled.entryId()).orElseThrow().lines()).hasSize(3);
        assertThat(ledger.trialBalance().balanced()).isTrue();
    }

    @Test
    void settlingTwiceReturnsTheSameEntryAndPostsOnce() {
        UUID a = funded(500);
        UUID b = funded(0);
        BatchView batch = batches.create("USD", List.of(new Obligation(a, b, 200)));
        BatchView first = batches.settle(batch.id());
        BatchView second = batches.settle(batch.id());
        assertThat(second.entryId()).isEqualTo(first.entryId());
        assertThat(balance(a)).isEqualTo(300);
        assertThat(entryCount("batch-settle:" + batch.id())).isEqualTo(1);
    }

    @Test
    void circularObligationsSettleWithNoEntry() {
        UUID a = funded(0);
        UUID b = funded(0);
        UUID c = funded(0);
        BatchView batch = batches.create("USD", List.of(new Obligation(a, b, 5), new Obligation(b, c, 5), new Obligation(c, a, 5)));
        BatchView settled = batches.settle(batch.id());
        assertThat(settled.status()).isEqualTo("SETTLED");
        assertThat(settled.entryId()).isNull();
    }

    @Test
    void failureInTheMiddleOfABatchRollsBackEveryPosition() {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ids.add(funded(1000));
        }
        ids.sort(Comparator.naturalOrder());
        UUID sink = funded(0);
        // Positions are applied in account id order. The third payer is the one that cannot cover its share,
        // so two accounts have already been changed in memory and the entry row is written when it fails.
        UUID broke = ids.get(2);
        jdbc.update("UPDATE accounts SET balance = 10 WHERE id = ?", broke);
        List<Obligation> obs = new ArrayList<>();
        for (UUID id : ids) {
            obs.add(new Obligation(id, sink, 100));
        }
        BatchView batch = batches.create("USD", obs);

        assertThatThrownBy(() -> batches.settle(batch.id()))
                .isInstanceOfSatisfying(LedgerException.class, e -> assertThat(e.kind()).isEqualTo(Kind.INSUFFICIENT_FUNDS));

        for (UUID id : ids) {
            assertThat(balance(id)).isEqualTo(id.equals(broke) ? 10 : 1000);
        }
        assertThat(balance(sink)).isZero();
        assertThat(entryCount("batch-settle:" + batch.id())).isZero();
        BatchView after = batches.get(batch.id());
        assertThat(after.status()).isEqualTo("FAILED");
        assertThat(after.failureReason()).contains("would go negative");

        // Top the account up and the same batch settles cleanly.
        jdbc.update("UPDATE accounts SET balance = 1000 WHERE id = ?", broke);
        BatchView settled = batches.settle(batch.id());
        assertThat(settled.status()).isEqualTo("SETTLED");
        assertThat(balance(sink)).isEqualTo(500);
    }

    @Test
    void concurrentSettleCallsPostOnce() throws Exception {
        UUID a = funded(1000);
        UUID b = funded(0);
        BatchView batch = batches.create("USD", List.of(new Obligation(a, b, 300)));
        int n = 12;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<BatchView>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            fs.add(pool.submit(() -> {
                start.await();
                return batches.settle(batch.id());
            }));
        }
        start.countDown();
        Set<UUID> entries = new HashSet<>();
        for (Future<BatchView> f : fs) {
            entries.add(f.get().entryId());
        }
        pool.shutdown();
        assertThat(entries).hasSize(1);
        assertThat(balance(a)).isEqualTo(700);
        assertThat(balance(b)).isEqualTo(300);
    }

    @Test
    void batchesAndTransfersRunningTogetherConserveMoney() throws Exception {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            ids.add(funded(10_000));
        }
        ExecutorService pool = Executors.newFixedThreadPool(16);
        List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < 8; t++) {
            int tid = t;
            fs.add(pool.submit(() -> {
                for (int i = 0; i < 10; i++) {
                    List<Obligation> obs = new ArrayList<>();
                    for (int k = 0; k < 6; k++) {
                        obs.add(new Obligation(ids.get(k), ids.get((k + 1 + tid % 4) % 6), 5 + k));
                    }
                    batches.settle(batches.create("USD", obs).id());
                }
                return null;
            }));
            fs.add(pool.submit(() -> {
                for (int i = 0; i < 30; i++) {
                    UUID from = ids.get((tid + i) % 6);
                    UUID to = ids.get((tid + i + 1) % 6);
                    ledger.transfer("mix-" + UUID.randomUUID(), from, to, 3, "mix");
                }
                return null;
            }));
        }
        for (Future<?> f : fs) {
            f.get();
        }
        pool.shutdown();
        assertThat(ids.stream().mapToLong(this::balance).sum()).isEqualTo(60_000L);
        assertThat(ledger.trialBalance().mismatchedAccounts()).isZero();
    }
}
