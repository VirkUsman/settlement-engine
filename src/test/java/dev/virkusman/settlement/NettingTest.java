package dev.virkusman.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import dev.virkusman.settlement.Netting.Obligation;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class NettingTest {

    private final UUID a = UUID.randomUUID();
    private final UUID b = UUID.randomUUID();
    private final UUID c = UUID.randomUUID();

    @Test
    void circularObligationsNetToNothing() {
        Map<UUID, Long> n = Netting.net(List.of(new Obligation(a, b, 100), new Obligation(b, c, 100), new Obligation(c, a, 100)));
        assertThat(n).isEmpty();
    }

    @Test
    void netsPerCounterparty() {
        Map<UUID, Long> n = Netting.net(List.of(new Obligation(a, b, 100), new Obligation(b, a, 30), new Obligation(b, c, 50)));
        assertThat(n).containsEntry(a, -70L).containsEntry(b, 20L).containsEntry(c, 50L);
    }

    @Test
    void positionsAlwaysSumToZero() {
        Random r = new Random(7);
        List<UUID> ids = java.util.stream.IntStream.range(0, 12).mapToObj(i -> UUID.randomUUID()).toList();
        List<Obligation> all = new java.util.ArrayList<>();
        for (int i = 0; i < 500; i++) {
            int p = r.nextInt(ids.size());
            int q = (p + 1 + r.nextInt(ids.size() - 1)) % ids.size();
            all.add(new Obligation(ids.get(p), ids.get(q), 1 + r.nextInt(1000)));
        }
        long sum = Netting.net(all).values().stream().mapToLong(Long::longValue).sum();
        assertThat(sum).isZero();
    }
}
