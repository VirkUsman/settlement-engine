package dev.virkusman.settlement;

import dev.virkusman.settlement.Views.Line;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/** Pure rules for journal entries, kept free of Spring and the database so they unit test cleanly. */
public final class EntryRules {
    private EntryRules() {
    }

    public static void validate(List<Line> lines) {
        if (lines == null || lines.size() < 2) {
            throw new LedgerException(LedgerException.Kind.INVALID_ENTRY, "an entry needs at least two lines");
        }
        long debits = 0;
        long credits = 0;
        try {
            for (Line l : lines) {
                if (l.amount() <= 0) {
                    throw new LedgerException(LedgerException.Kind.INVALID_ENTRY, "line amounts must be positive");
                }
                if (l.side() == Side.DEBIT) {
                    debits = Math.addExact(debits, l.amount());
                } else {
                    credits = Math.addExact(credits, l.amount());
                }
            }
        } catch (ArithmeticException e) {
            throw new LedgerException(LedgerException.Kind.INVALID_ENTRY, "entry total overflows");
        }
        if (debits != credits) {
            throw new LedgerException(LedgerException.Kind.UNBALANCED_ENTRY,
                    "debits " + debits + " do not equal credits " + credits);
        }
    }

    /** Order-insensitive fingerprint of a request, used to tell a replay from a key reused with other data. */
    public static String fingerprint(String description, UUID reversalOf, List<Line> lines) {
        StringBuilder sb = new StringBuilder();
        sb.append(description == null ? "" : description).append('|').append(reversalOf == null ? "" : reversalOf);
        lines.stream()
                .sorted(Comparator.comparing((Line l) -> l.accountId().toString())
                        .thenComparing(l -> l.side().code())
                        .thenComparingLong(Line::amount))
                .forEach(l -> sb.append('|').append(l.accountId()).append(':').append(l.side().code())
                        .append(':').append(l.amount()));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
