package dev.virkusman.settlement;

import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** Multilateral netting: collapse many payer-to-payee obligations into one signed position per account. */
public final class Netting {
    private Netting() {
    }

    public record Obligation(UUID payer, UUID payee, long amount) {
    }

    /**
     * Positive position means the account receives money overall, negative means it pays.
     * Accounts that net to zero are dropped. Positions always sum to zero.
     */
    public static Map<UUID, Long> net(Iterable<Obligation> obligations) {
        Map<UUID, Long> positions = new TreeMap<>();
        for (Obligation o : obligations) {
            positions.merge(o.payer(), -o.amount(), Math::addExact);
            positions.merge(o.payee(), o.amount(), Math::addExact);
        }
        positions.values().removeIf(v -> v == 0L);
        return positions;
    }
}
