package dev.virkusman.settlement;

import dev.virkusman.settlement.LedgerException.Kind;
import dev.virkusman.settlement.Netting.Obligation;
import dev.virkusman.settlement.Views.BatchView;
import dev.virkusman.settlement.Views.Line;
import dev.virkusman.settlement.Views.PostResult;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Clearing batches. Obligations are collected first, then settled in one journal entry that carries the
 * net position of every counterparty. Either every position lands or none does.
 */
@Service
public class BatchService {

    private final JdbcTemplate jdbc;
    private final LedgerService ledger;
    private final OptimisticRetry retry;
    private final TransactionTemplate requiresNew;

    public BatchService(JdbcTemplate jdbc, LedgerService ledger, OptimisticRetry retry, PlatformTransactionManager tm) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.retry = retry;
        this.requiresNew = new TransactionTemplate(tm);
        this.requiresNew.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public BatchView create(String currency, List<Obligation> obligations) {
        for (Obligation o : obligations) {
            if (o.amount() <= 0 || o.payer().equals(o.payee())) {
                throw new LedgerException(Kind.INVALID_ENTRY, "obligations need a positive amount and two different accounts");
            }
        }
        UUID id = UUID.randomUUID();
        requiresNew.executeWithoutResult(s -> {
            jdbc.update("INSERT INTO settlement_batches (id, currency, status) VALUES (?, ?, 'OPEN')", id, currency);
            List<Object[]> rows = new ArrayList<>();
            for (Obligation o : obligations) {
                rows.add(new Object[]{id, o.payer(), o.payee(), o.amount()});
            }
            jdbc.batchUpdate("INSERT INTO obligations (batch_id, payer_account_id, payee_account_id, amount) VALUES (?, ?, ?, ?)", rows);
        });
        return get(id);
    }

    public BatchView get(UUID id) {
        return jdbc.query("""
                SELECT b.id, b.currency, b.status, b.entry_id, b.failure_reason, b.settled_at,
                       (SELECT count(*) FROM obligations o WHERE o.batch_id = b.id) AS n
                FROM settlement_batches b WHERE b.id = ?""", (rs, i) -> {
            Timestamp ts = rs.getTimestamp("settled_at");
            return new BatchView(rs.getObject("id", UUID.class), rs.getString("currency"), rs.getString("status"),
                    rs.getObject("entry_id", UUID.class), rs.getString("failure_reason"), rs.getInt("n"),
                    ts == null ? null : ts.toInstant());
        }, id).stream().findFirst().orElseThrow(() -> new LedgerException(Kind.BATCH_NOT_FOUND, "no batch " + id));
    }

    /** Settle a batch. Calling it again on a settled batch returns the same result and posts nothing. */
    public BatchView settle(UUID id) {
        try {
            retry.run(() -> settleInTx(id));
        } catch (LedgerException e) {
            if (e.kind() == Kind.INSUFFICIENT_FUNDS || e.kind() == Kind.CURRENCY_MISMATCH || e.kind() == Kind.INVALID_ENTRY
                    || e.kind() == Kind.ACCOUNT_NOT_FOUND) {
                markFailed(id, e.getMessage());
            }
            throw e;
        }
        return get(id);
    }

    private Boolean settleInTx(UUID id) {
        // Row lock: two settle calls for one batch run one after the other, the second sees SETTLED.
        String status = jdbc.query("SELECT status FROM settlement_batches WHERE id = ? FOR UPDATE",
                (rs, i) -> rs.getString(1), id).stream().findFirst()
                .orElseThrow(() -> new LedgerException(Kind.BATCH_NOT_FOUND, "no batch " + id));
        if (status.equals("SETTLED")) {
            return true;
        }
        List<Obligation> obligations = jdbc.query(
                "SELECT payer_account_id, payee_account_id, amount FROM obligations WHERE batch_id = ?",
                (rs, i) -> new Obligation(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getLong(3)), id);
        Map<UUID, Long> positions = Netting.net(obligations);
        if (positions.isEmpty()) {
            jdbc.update("UPDATE settlement_batches SET status = 'SETTLED', settled_at = now(), failure_reason = NULL WHERE id = ?", id);
            return true;
        }
        Map<UUID, Account> accounts = ledger.load(new ArrayList<>(positions.keySet()));
        String currency = jdbc.queryForObject("SELECT currency FROM settlement_batches WHERE id = ?", String.class, id);
        List<Line> lines = new ArrayList<>();
        for (Map.Entry<UUID, Long> p : positions.entrySet()) {
            Account a = accounts.get(p.getKey());
            if (!a.getCurrency().equals(currency)) {
                throw new LedgerException(Kind.CURRENCY_MISMATCH, "account " + a.getCode() + " is not in " + currency);
            }
            if (a.getNormalSide() != Side.CREDIT) {
                throw new LedgerException(Kind.INVALID_ENTRY, "settlement accounts must be credit-normal: " + a.getCode());
            }
            long amount = Math.abs(p.getValue());
            lines.add(new Line(a.getId(), p.getValue() > 0 ? Side.CREDIT : Side.DEBIT, amount));
        }
        PostResult posted = ledger.postInTx(new LedgerService.PostCommand(
                "batch-settle:" + id, "Settlement of batch " + id, null, lines), accounts);
        jdbc.update("UPDATE settlement_batches SET status = 'SETTLED', entry_id = ?, settled_at = now(), failure_reason = NULL WHERE id = ?",
                posted.entry().id(), id);
        return true;
    }

    private void markFailed(UUID id, String reason) {
        requiresNew.executeWithoutResult(s -> jdbc.update(
                "UPDATE settlement_batches SET status = 'FAILED', failure_reason = ? WHERE id = ? AND status <> 'SETTLED'", reason, id));
    }
}
