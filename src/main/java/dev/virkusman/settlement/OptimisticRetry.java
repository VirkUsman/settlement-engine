package dev.virkusman.settlement;

import jakarta.persistence.OptimisticLockException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs a unit of work in a fresh READ COMMITTED transaction and re-runs it from the top when it loses a
 * concurrency race: a failed @Version check, a deadlock, or a serialization failure. Business errors are not
 * retried. Backoff is randomised so colliding writers do not stay in lockstep.
 *
 * <p>The isolation level is set here rather than taken from the connection because the idempotency path
 * depends on it: a request that loses the race on the idempotency key reads the winner's row in a new
 * statement, which only sees it under READ COMMITTED. With a pool or database defaulting to REPEATABLE READ
 * the losers failed with "could not serialize access" instead of replaying.
 */
@Component
public class OptimisticRetry {

    private final TransactionTemplate tx;
    private final int maxAttempts;
    private final AtomicLong retries = new AtomicLong();

    public OptimisticRetry(PlatformTransactionManager tm, @Value("${settlement.retry.max-attempts:200}") int maxAttempts) {
        this.tx = new TransactionTemplate(tm);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.maxAttempts = maxAttempts;
    }

    public <T> T run(Supplier<T> work) {
        for (int attempt = 1; ; attempt++) {
            try {
                return tx.execute(status -> work.get());
            } catch (ConcurrencyFailureException | OptimisticLockException e) {
                if (attempt >= maxAttempts) {
                    throw new LedgerException(LedgerException.Kind.CONTENTION,
                            "gave up after " + attempt + " attempts, accounts are too contended");
                }
                retries.incrementAndGet();
                sleep(backoffMillis(attempt));
            }
        }
    }

    /** Upper bound grows with the attempt number and is capped, the actual wait is uniform below it. */
    static long backoffMillis(int attempt) {
        long cap = Math.min(25L, 1L << Math.min(attempt, 5));
        return ThreadLocalRandom.current().nextLong(cap + 1);
    }

    private static void sleep(long ms) {
        if (ms <= 0) {
            Thread.onSpinWait();
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LedgerException(LedgerException.Kind.CONTENTION, "interrupted while retrying");
        }
    }

    public long retryCount() {
        return retries.get();
    }
}
