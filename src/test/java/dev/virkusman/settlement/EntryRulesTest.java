package dev.virkusman.settlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.virkusman.settlement.LedgerException.Kind;
import dev.virkusman.settlement.Views.Line;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class EntryRulesTest {

    private final UUID a = UUID.randomUUID();
    private final UUID b = UUID.randomUUID();

    @Test
    void acceptsBalancedEntry() {
        EntryRules.validate(List.of(new Line(a, Side.DEBIT, 100), new Line(b, Side.CREDIT, 100)));
    }

    @Test
    void acceptsSplitEntry() {
        EntryRules.validate(List.of(new Line(a, Side.DEBIT, 100), new Line(b, Side.CREDIT, 60), new Line(b, Side.CREDIT, 40)));
    }

    @Test
    void rejectsUnbalancedEntry() {
        assertThatThrownBy(() -> EntryRules.validate(List.of(new Line(a, Side.DEBIT, 100), new Line(b, Side.CREDIT, 99))))
                .isInstanceOfSatisfying(LedgerException.class, e -> assertThat(e.kind()).isEqualTo(Kind.UNBALANCED_ENTRY));
    }

    @Test
    void rejectsSingleLineAndNonPositiveAmounts() {
        assertThatThrownBy(() -> EntryRules.validate(List.of(new Line(a, Side.DEBIT, 5))))
                .isInstanceOfSatisfying(LedgerException.class, e -> assertThat(e.kind()).isEqualTo(Kind.INVALID_ENTRY));
        assertThatThrownBy(() -> EntryRules.validate(List.of(new Line(a, Side.DEBIT, 0), new Line(b, Side.CREDIT, 0))))
                .isInstanceOf(LedgerException.class);
        assertThatThrownBy(() -> EntryRules.validate(List.of(new Line(a, Side.DEBIT, -1), new Line(b, Side.CREDIT, -1))))
                .isInstanceOf(LedgerException.class);
    }

    @Test
    void rejectsOverflow() {
        assertThatThrownBy(() -> EntryRules.validate(List.of(new Line(a, Side.DEBIT, Long.MAX_VALUE),
                new Line(a, Side.DEBIT, 1), new Line(b, Side.CREDIT, 1))))
                .isInstanceOfSatisfying(LedgerException.class, e -> assertThat(e.kind()).isEqualTo(Kind.INVALID_ENTRY));
    }

    @Test
    void fingerprintIgnoresLineOrderButNotContent() {
        Line l1 = new Line(a, Side.DEBIT, 10);
        Line l2 = new Line(b, Side.CREDIT, 10);
        String h1 = EntryRules.fingerprint("x", null, List.of(l1, l2));
        assertThat(EntryRules.fingerprint("x", null, List.of(l2, l1))).isEqualTo(h1);
        assertThat(EntryRules.fingerprint("y", null, List.of(l1, l2))).isNotEqualTo(h1);
        assertThat(EntryRules.fingerprint("x", null, List.of(l1, new Line(b, Side.CREDIT, 11)))).isNotEqualTo(h1);
        assertThat(EntryRules.fingerprint("x", UUID.randomUUID(), List.of(l1, l2))).isNotEqualTo(h1);
        assertThat(h1).hasSize(64);
    }
}
