package dev.virkusman.settlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.virkusman.settlement.LedgerException.Kind;
import dev.virkusman.settlement.Views.PostResult;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class LedgerIT extends PostgresIT {

    @Autowired
    DataSource dataSource;

    @Test
    void transferMovesBalanceAndWritesBalancedEntry() {
        UUID a = funded(1000);
        UUID b = funded(0);
        PostResult r = ledger.transfer("k-" + UUID.randomUUID(), a, b, 250, "rent");
        assertThat(balance(a)).isEqualTo(750);
        assertThat(balance(b)).isEqualTo(250);
        assertThat(r.entry().lines()).hasSize(2);
        assertThat(ledger.findEntry(r.entry().id()).orElseThrow().lines()).hasSize(2);
        assertThat(ledger.trialBalance().balanced()).isTrue();
        assertThat(ledger.trialBalance().mismatchedAccounts()).isZero();
    }

    @Test
    void overdraftIsRejectedAndLeavesNothingBehind() {
        UUID a = funded(100);
        UUID b = funded(0);
        String key = "over-" + UUID.randomUUID();
        assertThatThrownBy(() -> ledger.transfer(key, a, b, 101, "too much"))
                .isInstanceOfSatisfying(LedgerException.class, e -> assertThat(e.kind()).isEqualTo(Kind.INSUFFICIENT_FUNDS));
        assertThat(balance(a)).isEqualTo(100);
        assertThat(balance(b)).isZero();
        assertThat(entryCount(key)).isZero();
    }

    @Test
    void reversalPostsMirrorEntryAndLeavesOriginalAlone() {
        UUID a = funded(500);
        UUID b = funded(0);
        PostResult original = ledger.transfer("k-" + UUID.randomUUID(), a, b, 200, "mistake");
        PostResult reversal = ledger.reverse(original.entry().id(), "rev-" + UUID.randomUUID(), null);
        assertThat(balance(a)).isEqualTo(500);
        assertThat(balance(b)).isZero();
        assertThat(reversal.entry().reversalOf()).isEqualTo(original.entry().id());
        assertThat(ledger.findEntry(original.entry().id()).orElseThrow().lines()).hasSize(2);
        assertThatThrownBy(() -> ledger.reverse(original.entry().id(), "rev2-" + UUID.randomUUID(), null))
                .isInstanceOfSatisfying(LedgerException.class, e -> assertThat(e.kind()).isEqualTo(Kind.ALREADY_REVERSED));
        assertThat(balance(a)).isEqualTo(500);
    }

    @Test
    void databaseRefusesAnUnbalancedEntryEvenWhenTheServiceIsBypassed() throws Exception {
        UUID a = account(false);
        UUID entry = UUID.randomUUID();
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            exec(c, "INSERT INTO journal_entries (id, idempotency_key, request_hash) VALUES ('" + entry + "', 'raw-" + entry + "', 'x')");
            exec(c, "INSERT INTO postings (entry_id, account_id, side, amount, line_no) VALUES ('" + entry + "', '" + a + "', 'D', 10, 1)");
            exec(c, "INSERT INTO postings (entry_id, account_id, side, amount, line_no) VALUES ('" + entry + "', '" + a + "', 'C', 9, 2)");
            assertThatThrownBy(c::commit).isInstanceOf(SQLException.class).hasMessageContaining("not balanced");
            c.rollback();
        }
        assertThat(entryCount("raw-" + entry)).isZero();
    }

    @Test
    void databaseRefusesAnEntryWithNoPostings() throws Exception {
        UUID entry = UUID.randomUUID();
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            exec(c, "INSERT INTO journal_entries (id, idempotency_key, request_hash) VALUES ('" + entry + "', 'empty-" + entry + "', 'x')");
            assertThatThrownBy(c::commit).isInstanceOf(SQLException.class).hasMessageContaining("not balanced");
            c.rollback();
        }
    }

    @Test
    void ledgerRowsCannotBeUpdatedOrDeleted() {
        UUID a = funded(100);
        UUID b = funded(0);
        PostResult r = ledger.transfer("k-" + UUID.randomUUID(), a, b, 10, "x");
        assertThatThrownBy(() -> jdbc.update("UPDATE postings SET amount = 1 WHERE entry_id = ?", r.entry().id()))
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM postings WHERE entry_id = ?", r.entry().id()))
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("UPDATE journal_entries SET description = 'edited' WHERE id = ?", r.entry().id()))
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM journal_entries WHERE id = ?", r.entry().id()))
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.execute("TRUNCATE postings CASCADE")).hasMessageContaining("append-only");
    }

    @Test
    void databaseRefusesANegativeBalanceOnAnAccountThatForbidsIt() {
        UUID a = account(false);
        assertThatThrownBy(() -> jdbc.update("UPDATE accounts SET balance = -1 WHERE id = ?", a))
                .hasMessageContaining("balance_non_negative");
    }

    @Test
    void mixedCurrenciesAreRejected() {
        UUID usd = account(true);
        UUID eur = ledger.createAccount("E-" + UUID.randomUUID(), "eur", "EUR", Side.CREDIT, true).id();
        assertThatThrownBy(() -> ledger.transfer("k-" + UUID.randomUUID(), usd, eur, 5, "fx"))
                .isInstanceOfSatisfying(LedgerException.class, e -> assertThat(e.kind()).isEqualTo(Kind.CURRENCY_MISMATCH));
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.execute();
        }
    }
}
