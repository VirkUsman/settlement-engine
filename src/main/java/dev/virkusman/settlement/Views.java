package dev.virkusman.settlement;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class Views {
    private Views() {
    }

    public record Line(UUID accountId, Side side, long amount) {
    }

    public record EntryView(UUID id, String idempotencyKey, String description, UUID reversalOf,
                            Instant createdAt, List<Line> lines) {
    }

    public record PostResult(EntryView entry, boolean replayed) {
    }

    public record AccountView(UUID id, String code, String name, String currency, Side normalSide,
                              boolean allowNegative, long balance, long version) {
        public static AccountView of(Account a) {
            return new AccountView(a.getId(), a.getCode(), a.getName(), a.getCurrency(), a.getNormalSide(),
                    a.isAllowNegative(), a.getBalance(), a.getVersion() == null ? 0 : a.getVersion());
        }
    }

    public record TrialBalance(long debits, long credits, boolean balanced, long mismatchedAccounts) {
    }

    public record BatchView(UUID id, String currency, String status, UUID entryId, String failureReason,
                            int obligations, Instant settledAt) {
    }
}
