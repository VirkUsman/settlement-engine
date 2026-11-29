package dev.virkusman.settlement;

import dev.virkusman.settlement.LedgerException.Kind;
import dev.virkusman.settlement.Views.AccountView;
import dev.virkusman.settlement.Views.EntryView;
import dev.virkusman.settlement.Views.Line;
import dev.virkusman.settlement.Views.PostResult;
import dev.virkusman.settlement.Views.TrialBalance;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class LedgerService {

    public record PostCommand(String key, String description, UUID reversalOf, List<Line> lines) {
    }

    private record Stored(UUID id, String hash) {
    }

    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final OptimisticRetry retry;

    public LedgerService(JdbcTemplate jdbc, AccountRepository accounts, OptimisticRetry retry) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.retry = retry;
    }

    public AccountView createAccount(String code, String name, String currency, Side normalSide, boolean allowNegative) {
        try {
            return AccountView.of(accounts.saveAndFlush(new Account(code, name, currency, normalSide, allowNegative)));
        } catch (DataIntegrityViolationException e) {
            throw new LedgerException(Kind.DUPLICATE_ACCOUNT, "account code already exists: " + code);
        }
    }

    public AccountView getAccount(UUID id) {
        return accounts.findById(id).map(AccountView::of)
                .orElseThrow(() -> new LedgerException(Kind.ACCOUNT_NOT_FOUND, "no account " + id));
    }

    /** Move value from one account to another. Both accounts must share a normal side so the entry balances. */
    public PostResult transfer(String key, UUID from, UUID to, long amount, String description) {
        if (from.equals(to)) {
            throw new LedgerException(Kind.INVALID_ENTRY, "source and destination are the same account");
        }
        if (amount <= 0) {
            throw new LedgerException(Kind.INVALID_ENTRY, "amount must be positive");
        }
        return retry.run(() -> {
            Map<UUID, Account> loaded = load(List.of(from, to));
            Account a = loaded.get(from);
            Account b = loaded.get(to);
            if (a.getNormalSide() != b.getNormalSide()) {
                throw new LedgerException(Kind.INVALID_ENTRY, "transfers need accounts with the same normal side");
            }
            List<Line> lines = List.of(new Line(from, a.getNormalSide().opposite(), amount),
                    new Line(to, b.getNormalSide(), amount));
            return postInTx(new PostCommand(key, description, null, lines), loaded);
        });
    }

    /** Post an arbitrary balanced entry. */
    public PostResult post(PostCommand cmd) {
        return retry.run(() -> postInTx(cmd, null));
    }

    /** Post the mirror image of an entry. The original row is never touched. */
    public PostResult reverse(UUID entryId, String key, String description) {
        return retry.run(() -> {
            EntryView original = findEntry(entryId)
                    .orElseThrow(() -> new LedgerException(Kind.ENTRY_NOT_FOUND, "no entry " + entryId));
            List<Line> flipped = original.lines().stream()
                    .map(l -> new Line(l.accountId(), l.side().opposite(), l.amount())).toList();
            String text = description == null || description.isBlank() ? "Reversal of " + entryId : description;
            return postInTx(new PostCommand(key, text, entryId, flipped), null);
        });
    }

    /**
     * The write path. Must run inside a transaction that the caller retries on a version conflict.
     * The entry row goes in first: a second request with the same key blocks on the unique index until the
     * first one commits, then sees the stored result instead of posting twice.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public PostResult postInTx(PostCommand cmd, Map<UUID, Account> preloaded) {
        EntryRules.validate(cmd.lines());
        String hash = EntryRules.fingerprint(cmd.description(), cmd.reversalOf(), cmd.lines());
        UUID entryId = UUID.randomUUID();
        List<Timestamp> created = jdbc.query("""
                INSERT INTO journal_entries (id, idempotency_key, request_hash, description, reversal_of)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING RETURNING created_at""",
                (rs, i) -> rs.getTimestamp(1),
                entryId, cmd.key(), hash, cmd.description() == null ? "" : cmd.description(), cmd.reversalOf());
        if (created.isEmpty()) {
            return replay(cmd, hash);
        }

        Map<UUID, Account> byId = preloaded != null ? preloaded : load(cmd.lines().stream().map(Line::accountId).distinct().toList());
        String currency = byId.values().iterator().next().getCurrency();
        Map<UUID, Long> deltas = new TreeMap<>();
        for (Line l : cmd.lines()) {
            Account acc = byId.get(l.accountId());
            if (acc == null) {
                throw new LedgerException(Kind.ACCOUNT_NOT_FOUND, "no account " + l.accountId());
            }
            if (!acc.getCurrency().equals(currency)) {
                throw new LedgerException(Kind.CURRENCY_MISMATCH, "entry mixes currencies");
            }
            deltas.merge(l.accountId(), acc.delta(l.side(), l.amount()), Math::addExact);
        }
        for (Map.Entry<UUID, Long> d : deltas.entrySet()) {
            Account acc = byId.get(d.getKey());
            acc.apply(d.getValue());
            if (acc.getBalance() < 0 && !acc.isAllowNegative()) {
                throw new LedgerException(Kind.INSUFFICIENT_FUNDS, "account " + acc.getCode() + " would go negative");
            }
        }

        List<Object[]> rows = new ArrayList<>();
        int n = 0;
        for (Line l : cmd.lines()) {
            rows.add(new Object[]{entryId, l.accountId(), l.side().code(), l.amount(), ++n});
        }
        jdbc.batchUpdate("INSERT INTO postings (entry_id, account_id, side, amount, line_no) VALUES (?, ?, ?, ?, ?)", rows);
        // Flush inside the transaction so a stale @Version surfaces here, where the retry loop catches it.
        accounts.flush();
        return new PostResult(new EntryView(entryId, cmd.key(), cmd.description(), cmd.reversalOf(), created.get(0).toInstant(), cmd.lines()), false);
    }

    private PostResult replay(PostCommand cmd, String hash) {
        Optional<Stored> existing = jdbc.query(
                "SELECT id, request_hash FROM journal_entries WHERE idempotency_key = ?",
                (rs, i) -> new Stored(rs.getObject("id", UUID.class), rs.getString("request_hash").trim()),
                cmd.key()).stream().findFirst();
        if (existing.isEmpty()) {
            if (cmd.reversalOf() != null) {
                throw new LedgerException(Kind.ALREADY_REVERSED, "entry " + cmd.reversalOf() + " is already reversed");
            }
            throw new IllegalStateException("insert skipped without a conflicting key");
        }
        if (!existing.get().hash().equals(hash)) {
            throw new LedgerException(Kind.IDEMPOTENCY_KEY_REUSED,
                    "idempotency key " + cmd.key() + " was already used with a different request");
        }
        return new PostResult(findEntry(existing.get().id()).orElseThrow(), true);
    }

    @Transactional(readOnly = true)
    public Optional<EntryView> findEntry(UUID id) {
        List<EntryView> found = jdbc.query("""
                SELECT id, idempotency_key, description, reversal_of, created_at
                FROM journal_entries WHERE id = ?""", (rs, i) -> {
            Timestamp ts = rs.getTimestamp("created_at");
            return new EntryView(rs.getObject("id", UUID.class), rs.getString("idempotency_key"),
                    rs.getString("description"), rs.getObject("reversal_of", UUID.class),
                    ts == null ? null : ts.toInstant(), List.of());
        }, id);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        EntryView e = found.get(0);
        List<Line> lines = jdbc.query(
                "SELECT account_id, side, amount FROM postings WHERE entry_id = ? ORDER BY line_no",
                (rs, i) -> new Line(rs.getObject("account_id", UUID.class), Side.fromCode(rs.getString("side")),
                        rs.getLong("amount")), id);
        return Optional.of(new EntryView(e.id(), e.idempotencyKey(), e.description(), e.reversalOf(), e.createdAt(), lines));
    }

    @Transactional(readOnly = true)
    public TrialBalance trialBalance() {
        long[] sums = jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount) FILTER (WHERE side = 'D'), 0),
                       COALESCE(SUM(amount) FILTER (WHERE side = 'C'), 0) FROM postings""",
                (rs, i) -> new long[]{rs.getLong(1), rs.getLong(2)});
        Long mismatched = jdbc.queryForObject("""
                SELECT count(*) FROM accounts a WHERE a.balance <> COALESCE(
                  (SELECT SUM(CASE WHEN p.side = a.normal_side THEN p.amount ELSE -p.amount END)
                   FROM postings p WHERE p.account_id = a.id), 0)""", Long.class);
        return new TrialBalance(sums[0], sums[1], sums[0] == sums[1], mismatched == null ? 0 : mismatched);
    }

    Map<UUID, Account> load(List<UUID> ids) {
        Map<UUID, Account> map = new HashMap<>();
        for (Account a : accounts.findAllById(ids)) {
            map.put(a.getId(), a);
        }
        for (UUID id : ids) {
            if (!map.containsKey(id)) {
                throw new LedgerException(Kind.ACCOUNT_NOT_FOUND, "no account " + id);
            }
        }
        return map;
    }
}
