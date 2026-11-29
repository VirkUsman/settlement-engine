# settlement-engine

A double-entry ledger and batch settlement service. Java 21, Spring Boot 3.5, Postgres 16, Flyway, Maven.

It keeps accounts, posts balanced journal entries, moves money between accounts under heavy concurrency without losing a cent, and settles clearing batches by netting positions per counterparty in one atomic entry.

## What it guarantees

| Guarantee | Where it is enforced |
|---|---|
| Debits equal credits in every entry, and an entry has at least two lines | service (`EntryRules`) and a deferred constraint trigger in Postgres that fires at COMMIT |
| The ledger is append-only | triggers reject UPDATE, DELETE and TRUNCATE on `journal_entries` and `postings`; mistakes are fixed with a reversal entry |
| A balance never goes below zero on an account that forbids it | service check plus a `CHECK` constraint on `accounts` |
| Two writers never overwrite each other | `@Version` on `Account`, a conflict re-runs the whole transaction |
| A retried request does not post twice | unique `idempotency_key` on the entry, inserted first in the transaction |
| A batch settles completely or not at all | one journal entry for the whole batch in one transaction |

## Architecture

```
REST (Api)  ->  LedgerService  ->  Postgres
                BatchService   ->  LedgerService.postInTx
                OptimisticRetry (transaction + retry loop around every write)
```

- **Accounts** hold a denormalised `balance` (bigint minor units, no floating point) and a `version`. An account has a normal side. A posting on that side raises the balance, a posting on the other side lowers it.
- **Journal entries and postings** are the source of truth. `GET /api/ledger/trial-balance` re-adds every posting and compares each account's stored balance with what its postings add up to. The integration tests assert zero mismatches after every concurrent run.
- **Posting an entry** runs in one transaction: insert the entry row (`ON CONFLICT DO NOTHING`), load the accounts, apply the deltas, refuse overdrafts, insert the postings, flush. The flush is inside the transaction so a stale `@Version` throws where the retry loop can catch it. The retry loop re-runs the whole unit with randomised, capped backoff. Business errors are not retried.
- **Idempotency.** The entry row is inserted before anything else. A second request with the same key blocks on the unique index until the first commits, then reads the stored entry. Same key and same payload returns the stored entry (HTTP 200, `Idempotency-Replayed: true`). Same key and a different payload is refused with 422. The payload fingerprint is a SHA-256 over the description and the sorted lines, so line order does not matter.
- **Reversals** post the mirror image of an entry with `reversal_of` set. A unique constraint on `reversal_of` means an entry can be reversed once; a second try returns 409.
- **Clearing batches.** `POST /api/batches` stores obligations (payer, payee, amount). `POST /api/batches/{id}/settle` takes a row lock on the batch, nets every obligation into one signed position per account (`Netting`), and posts a single entry with one line per account that has a non-zero position. If any account cannot cover its position, the transaction rolls back, the batch is marked `FAILED` with the reason in a separate transaction, and it can be settled again once the account is funded. Settling a settled batch returns the stored result. Obligations that cancel out settle with no entry at all.
- **Errors** are `application/problem+json` with a stable `code` field: 400 validation, 404 unknown account, entry or batch, 409 duplicate account code or already reversed, 422 insufficient funds, unbalanced entry, currency mismatch, idempotency key reuse, 503 when an account stayed too contended through every retry.

### API

| Method | Path | Notes |
|---|---|---|
| POST | `/api/accounts` | `code`, `name`, `currency`, `normalSide` (DEBIT or CREDIT), `allowNegative` |
| GET | `/api/accounts/{id}` | balance and version |
| POST | `/api/transfers` | header `Idempotency-Key`; `from`, `to`, `amount` |
| POST | `/api/entries` | header `Idempotency-Key`; arbitrary balanced lines |
| POST | `/api/entries/{id}/reverse` | header `Idempotency-Key` |
| GET | `/api/entries/{id}` | entry and its lines |
| POST | `/api/batches`, GET `/api/batches/{id}`, POST `/api/batches/{id}/settle` | clearing |
| GET | `/api/ledger/trial-balance` | total debits, total credits, accounts whose balance disagrees with their postings |

## Trade-offs

- **Optimistic locking is cheap when accounts are spread out and bad when one account is hot.** Every writer reads the balance, so writers on one account collide and all but one retry. The hot-account rows below show it: throughput stops scaling and the p99 climbs to over a second. A `SELECT ... FOR UPDATE` on the hot account would queue writers instead of redoing their work. I kept optimistic locking because the brief asked for it and because it never holds a row lock across application logic, but a production ledger with a few very busy accounts (a fee account, a settlement account) would want pessimistic locking or a sharded balance for those.
- **The balance is stored on the account** so reads are one row. The cost is that every posting is a write to a shared row. The alternative, computing balance from postings, makes writes parallel and reads slow. `trial-balance` shows the two always agree.
- **Transfers and batches need accounts on the same normal side**, otherwise a two-line entry could not balance. Mixed-side entries go through `POST /api/entries`.
- **A reversal obeys the same overdraft rule as any entry.** If the money has already been spent, reversing the original fails with 422 instead of driving the account negative.
- **Single currency per entry.** There is no FX.
- **No authentication, no pagination, no multi-tenant isolation.** This is the ledger core, not a product.
- **Idempotency keys never expire.** They live on the entry row, so the ledger is the only record. A production system would add a retention window for the key but keep the entry.

## Run it

Needs Docker for the compose route, or a local Postgres 16 (`DB_URL`, `DB_USER`, `DB_PASSWORD`) for running the jar directly.

```
docker compose up --build            # app on http://localhost:8080, APP_PORT to change it
curl -s localhost:8080/actuator/health
```

Try it:

```
A=$(curl -s -XPOST localhost:8080/api/accounts -H 'content-type: application/json' \
  -d '{"code":"ISSUER","name":"Issuer","currency":"USD","normalSide":"CREDIT","allowNegative":true}' | jq -r .id)
B=$(curl -s -XPOST localhost:8080/api/accounts -H 'content-type: application/json' \
  -d '{"code":"ALICE","name":"Alice","currency":"USD","normalSide":"CREDIT"}' | jq -r .id)
curl -s -XPOST localhost:8080/api/transfers -H 'content-type: application/json' -H 'Idempotency-Key: fund-1' \
  -d "{\"from\":\"$A\",\"to\":\"$B\",\"amount\":1000}"
```

Sending the last request again returns 200 with the same entry. Changing the amount with the same key returns 422.

## Tests

```
mvn verify
```

`mvn verify` runs 10 unit tests and 23 integration tests. The integration tests start a real `postgres:16` container through Testcontainers on a random port (works on a GitHub Actions ubuntu runner). On a Mac using Colima, set `DOCKER_HOST=unix://$HOME/.colima/default/docker.sock` and `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock`.

What the integration tests cover:

- 32 threads making random transfers across 20 accounts: total balance is conserved, no account below zero, entry count equals successful transfers, trial balance holds.
- 32 threads on two hot accounts: same checks, and at least one optimistic retry happened.
- 32 threads draining one account in 7-unit steps from 1000: exactly 142 transfers succeed, 6 is left, nothing is overdrawn.
- 24 threads sending one idempotency key with one payload: one entry, one fresh result, 23 replays, balances moved once. Two different payloads racing on one key: exactly one wins.
- A batch where the third of five payers cannot pay: every balance is unchanged, no entry exists, the batch is `FAILED`, and after funding the same batch settles.
- 12 threads settling the same batch: one entry. Batches and transfers running together on the same accounts conserve the total.
- The database itself refuses an unbalanced entry (inserted over raw JDBC, bypassing the service), an entry with no postings, UPDATE, DELETE and TRUNCATE on ledger tables, and a negative balance.
- HTTP: 201 then 200 on replay, 422 problem+json on key reuse and on overdraft, 400 on a missing header or a negative amount, 404, 409.

Last run on this machine: 33 of 33 passed.

## Review findings

| What | Why it mattered | Fix | Test |
|---|---|---|---|
| A JSON amount of `10.5` was accepted and truncated to 10; `"10"` as a string was accepted too | Amounts are integer minor units. A client that sent a decimal moved a different amount than it asked for and got a 201 | `accept-float-as-int: false` and `allow-coercion-of-scalars: false` in `application.yml`, so both are a 400 | `MoneyInputIT` (failed with 201 before) |
| The idempotency path assumed READ COMMITTED without setting it | The loser of a same-key race reads the winner's row in a new statement, which only sees it under READ COMMITTED. With the pool defaulting to REPEATABLE READ the losers failed with `could not serialize access due to concurrent update` instead of replaying | Every service transaction is explicitly READ COMMITTED | `RepeatableReadDefaultIT` sets the connections to REPEATABLE READ and races 16 requests on one key (failed before) |
| Only `@Version` conflicts were retried | A deadlock (40P01) or serialization failure (40001) went back to the client as a 500 although rerunning the transaction is the right answer | The retry loop now catches Spring's `ConcurrencyFailureException`, the parent of optimistic, deadlock and serialization failures | covered by the test above, which raises 40001 when the isolation is not pinned |

Checked and found correct, with a test added where there was none: twelve concurrent reversals of one entry with different keys produce exactly one reversal and eleven `ALREADY_REVERSED` (`ReversalRaceIT`), because `reversal_of` is unique and the insert waits on that index. Debits equal credits through the deferred constraint trigger; balances are `bigint` minor units with `Math.addExact`; a batch settles in one entry inside one transaction with the batch row locked, so it lands whole or not at all.

All 38 tests pass with `mvn verify` (unit tests, the integration tests on Postgres 16 through Testcontainers, and the benchmark class in its short form).

## Benchmark

Measured on an Apple Silicon Mac (10 cores) with Postgres 16 in a Docker container inside a Colima VM (4 vCPU, 6 GB), default Postgres settings with `fsync` on, Hikari pool of 40, 1,001 accounts. Each cell is 3 seconds of warmup then 10 seconds measured. It calls the service layer directly, so HTTP and JSON are not in the numbers. In the `spread` scenario each transfer picks two random accounts; in `hot` every transfer pays into the same single account.

```
mvn test -Dtest=TransferBenchmark -Dbench=true -Dsurefire.failIfNoSpecifiedTests=false
```

Rerun after the review fixes below (same command and machine):

| scenario | threads | transfers/s | optimistic retries/s | p50 ms | p99 ms | gave up |
|---|---|---|---|---|---|---|
| spread | 1 | 243 | 0 | 4.0 | 5.5 | 0 |
| spread | 8 | 1794 | 39 | 4.3 | 10.2 | 0 |
| spread | 32 | 3783 | 341 | 7.6 | 21.1 | 0 |
| hot | 1 | 291 | 0 | 3.4 | 4.5 | 0 |
| hot | 8 | 273 | 585 | 4.0 | 276.0 | 0 |
| hot | 32 | 215 | 1753 | 69.5 | 893.7 | 0 |

The first run, before the fixes, gave 236, 1,544 and 2,253 transfers/s for spread and 268, 271 and 173 for hot. The fixes do not touch the hot path beyond setting the isolation level per transaction, so I read the higher spread numbers at 32 threads as run to run noise on a shared laptop, not as a speed-up. One run per cell, so treat the numbers as indicative. The Postgres container shares the machine with the benchmark client, and a transfer is a commit with `fsync`, which sets the single-thread ceiling (about 4 ms per transfer here).

How to read it:

- Spread accounts scale with threads (243 to 3,783 transfers/s in the rerun, 236 to 2,253 in the first run) until the 4 vCPUs of the database VM and the commit rate bound it. At 32 threads there is about one retry per ten transfers, because two writers rarely pick the same account.
- A hot account does not scale. 8 threads match 1 thread, and 32 threads are slower than 1 (215 against 291 transfers/s in the rerun), with roughly 1,750 retries per second and a p99 above a second. This is the cost of optimistic locking on one row, as described under trade-offs. The benchmark does not re-check balances; correctness is covered by the integration tests above. The `gave up` column counts transfers that exhausted 200 attempts.

## License

MIT
