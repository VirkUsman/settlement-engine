package dev.virkusman.settlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.virkusman.settlement.LedgerException.Kind;
import dev.virkusman.settlement.Views.PostResult;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@AutoConfigureMockMvc
class IdempotencyIT extends PostgresIT {

    @Autowired
    MockMvc mvc;

    @Test
    void sameKeySamePayloadUnderConcurrencyPostsExactlyOnce() throws Exception {
        UUID a = funded(1000);
        UUID b = funded(0);
        String key = "idem-" + UUID.randomUUID();
        int n = 24;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<PostResult>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            fs.add(pool.submit(() -> {
                start.await();
                return ledger.transfer(key, a, b, 100, "once");
            }));
        }
        start.countDown();
        Set<UUID> ids = new HashSet<>();
        int fresh = 0;
        for (Future<PostResult> f : fs) {
            PostResult r = f.get();
            ids.add(r.entry().id());
            if (!r.replayed()) {
                fresh++;
            }
        }
        pool.shutdown();
        assertThat(ids).hasSize(1);
        assertThat(fresh).isEqualTo(1);
        assertThat(entryCount(key)).isEqualTo(1);
        assertThat(balance(a)).isEqualTo(900);
        assertThat(balance(b)).isEqualTo(100);
    }

    @Test
    void sameKeyDifferentPayloadIsRefused() {
        UUID a = funded(1000);
        UUID b = funded(0);
        String key = "idem-" + UUID.randomUUID();
        ledger.transfer(key, a, b, 100, "first");
        assertThatThrownBy(() -> ledger.transfer(key, a, b, 101, "first"))
                .isInstanceOfSatisfying(LedgerException.class, e -> assertThat(e.kind()).isEqualTo(Kind.IDEMPOTENCY_KEY_REUSED));
        assertThat(balance(a)).isEqualTo(900);
    }

    @Test
    void sameKeyWithTwoDifferentPayloadsRacingLetsExactlyOneWin() throws Exception {
        UUID a = funded(1000);
        UUID b = funded(0);
        String key = "race-" + UUID.randomUUID();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Kind>> fs = new ArrayList<>();
        for (long amount : new long[]{10, 20}) {
            fs.add(pool.submit(() -> {
                start.await();
                try {
                    ledger.transfer(key, a, b, amount, "race");
                    return null;
                } catch (LedgerException e) {
                    return e.kind();
                }
            }));
        }
        start.countDown();
        List<Kind> results = new ArrayList<>();
        for (Future<Kind> f : fs) {
            results.add(f.get());
        }
        pool.shutdown();
        assertThat(results).containsExactlyInAnyOrder(null, Kind.IDEMPOTENCY_KEY_REUSED);
        assertThat(entryCount(key)).isEqualTo(1);
    }

    @Test
    void httpReplayReturns200WithSameBodyAndReuseReturns422ProblemJson() throws Exception {
        UUID a = funded(1000);
        UUID b = funded(0);
        String key = "http-" + UUID.randomUUID();
        String body = "{\"from\":\"" + a + "\",\"to\":\"" + b + "\",\"amount\":50,\"description\":\"http\"}";
        String first = mvc.perform(post("/api/transfers").header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String second = mvc.perform(post("/api/transfers").header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(header().string("Idempotency-Replayed", "true"))
                .andReturn().getResponse().getContentAsString();
        assertThat(second).isEqualTo(first);
        assertThat(balance(a)).isEqualTo(950);

        String other = body.replace("\"amount\":50", "\"amount\":51");
        mvc.perform(post("/api/transfers").header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content(other))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
    }

    @Test
    void validationAndDomainErrorsComeBackAsProblemJson() throws Exception {
        UUID a = funded(10);
        UUID b = funded(0);
        mvc.perform(post("/api/transfers").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"from\":\"" + a + "\",\"to\":\"" + b + "\",\"amount\":5}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        mvc.perform(post("/api/transfers").header("Idempotency-Key", "v-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"from\":\"" + a + "\",\"to\":\"" + b + "\",\"amount\":-5}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        mvc.perform(post("/api/transfers").header("Idempotency-Key", "v-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"from\":\"" + a + "\",\"to\":\"" + b + "\",\"amount\":500}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_FUNDS"));
        mvc.perform(get("/api/accounts/" + UUID.randomUUID())).andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        mvc.perform(post("/api/entries").header("Idempotency-Key", "u-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lines\":[{\"accountId\":\"" + a + "\",\"side\":\"DEBIT\",\"amount\":5},"
                                + "{\"accountId\":\"" + b + "\",\"side\":\"CREDIT\",\"amount\":4}]}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("UNBALANCED_ENTRY"));
        mvc.perform(get("/api/ledger/trial-balance")).andExpect(status().isOk()).andExpect(jsonPath("$.balanced").value(true));
    }

    @Test
    void duplicateAccountCodeIs409() throws Exception {
        String body = "{\"code\":\"DUP-" + UUID.randomUUID() + "\",\"name\":\"x\",\"currency\":\"USD\",\"normalSide\":\"CREDIT\"}";
        mvc.perform(post("/api/accounts").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isCreated());
        mvc.perform(post("/api/accounts").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isConflict());
    }
}
