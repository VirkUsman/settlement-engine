package dev.virkusman.settlement;

import dev.virkusman.settlement.LedgerException.Kind;
import dev.virkusman.settlement.Views.Line;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * Service-layer throughput on a real Postgres 16 container. Not part of the normal build.
 * Run: mvn test -Dtest=TransferBenchmark -Dbench=true -Dsurefire.failIfNoSpecifiedTests=false
 */
@EnabledIfSystemProperty(named = "bench", matches = "true")
class TransferBenchmark extends PostgresIT {

    private static final int ACCOUNTS = 1000;
    private static final long WARMUP_MS = 3000;
    private static final long MEASURE_MS = 10000;

    @Test
    void run() throws Exception {
        List<UUID> spread = new ArrayList<>();
        UUID issuer = account(true);
        List<Line> fundingLines = new ArrayList<>();
        long each = 1_000_000_000L;
        for (int i = 0; i < ACCOUNTS + 1; i++) {
            UUID id = account(false);
            spread.add(id);
            fundingLines.add(new Line(id, Side.CREDIT, each));
        }
        fundingLines.add(new Line(issuer, Side.DEBIT, each * (ACCOUNTS + 1)));
        ledger.post(new LedgerService.PostCommand("bench-fund-" + UUID.randomUUID(), "bench funding", null, fundingLines));
        UUID hot = spread.get(0);
        List<UUID> others = spread.subList(1, spread.size());

        StringBuilder md = new StringBuilder();
        md.append("| scenario | threads | transfers/s | optimistic retries/s | p50 ms | p99 ms | gave up |\n");
        md.append("|---|---|---|---|---|---|---|\n");
        for (String scenario : new String[]{"spread", "hot"}) {
            for (int threads : new int[]{1, 8, 32}) {
                Result r = measure(scenario, threads, spread, others, hot);
                String row = String.format("| %s | %d | %.0f | %.0f | %.1f | %.1f | %d |%n", scenario, threads,
                        r.tps, r.retriesPerSec, r.p50, r.p99, r.failed);
                System.out.print("BENCH " + row);
                md.append(row);
            }
        }
        Path out = Path.of("target", "benchmark.md");
        Files.createDirectories(out.getParent());
        Files.writeString(out, md.toString());
    }

    private record Result(double tps, double retriesPerSec, double p50, double p99, long failed) {
    }

    private Result measure(String scenario, int threads, List<UUID> spread, List<UUID> others, UUID hot) throws Exception {
        run(scenario, threads, spread, others, hot, WARMUP_MS, false);
        return run(scenario, threads, spread, others, hot, MEASURE_MS, true);
    }

    private Result run(String scenario, int threads, List<UUID> spread, List<UUID> others, UUID hot,
                       long millis, boolean record) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicBoolean stop = new AtomicBoolean();
        AtomicLong failed = new AtomicLong();
        long retriesBefore = retry.retryCount();
        List<Future<long[]>> fs = new ArrayList<>();
        String runId = UUID.randomUUID().toString();
        for (int t = 0; t < threads; t++) {
            int tid = t;
            fs.add(pool.submit(() -> {
                long[] lat = new long[2_000_000 / Math.max(1, threads / 4 + 1)];
                int n = 0;
                start.await();
                ThreadLocalRandom rnd = ThreadLocalRandom.current();
                long i = 0;
                while (!stop.get()) {
                    UUID from;
                    UUID to;
                    if (scenario.equals("hot")) {
                        from = others.get(rnd.nextInt(others.size()));
                        to = hot;
                    } else {
                        from = spread.get(rnd.nextInt(spread.size()));
                        do {
                            to = spread.get(rnd.nextInt(spread.size()));
                        } while (to.equals(from));
                    }
                    long t0 = System.nanoTime();
                    try {
                        ledger.transfer(runId + "-" + tid + "-" + i++, from, to, 1, "bench");
                        if (n < lat.length) {
                            lat[n++] = System.nanoTime() - t0;
                        }
                    } catch (LedgerException e) {
                        if (e.kind() != Kind.CONTENTION) {
                            throw e;
                        }
                        failed.incrementAndGet();
                    }
                }
                return Arrays.copyOf(lat, n);
            }));
        }
        long t0 = System.nanoTime();
        start.countDown();
        Thread.sleep(millis);
        stop.set(true);
        List<long[]> all = new ArrayList<>();
        for (Future<long[]> f : fs) {
            all.add(f.get());
        }
        double secs = (System.nanoTime() - t0) / 1e9;
        pool.shutdown();
        long total = all.stream().mapToLong(a -> a.length).sum();
        long[] merged = new long[(int) total];
        int pos = 0;
        for (long[] a : all) {
            System.arraycopy(a, 0, merged, pos, a.length);
            pos += a.length;
        }
        Arrays.sort(merged);
        double p50 = merged.length == 0 ? 0 : merged[merged.length / 2] / 1e6;
        double p99 = merged.length == 0 ? 0 : merged[(int) Math.min(merged.length - 1, merged.length * 0.99)] / 1e6;
        return new Result(total / secs, (retry.retryCount() - retriesBefore) / secs, p50, p99, failed.get());
    }
}
