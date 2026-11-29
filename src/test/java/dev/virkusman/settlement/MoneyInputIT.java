package dev.virkusman.settlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Amounts are integer minor units. Jackson's default coerces a JSON 10.5 into the long 10, so before the fix a
 * client that sent a decimal amount moved a different amount than it asked for, with a 201.
 */
@AutoConfigureMockMvc
class MoneyInputIT extends PostgresIT {

    @Autowired
    MockMvc mvc;

    @Test
    void aFractionalAmountIsRefusedNotTruncated() throws Exception {
        UUID a = funded(1000);
        UUID b = funded(0);
        for (String amount : new String[]{"10.5", "10.0", "1e1"}) {
            mvc.perform(post("/api/transfers").header("Idempotency-Key", "frac-" + UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"from\":\"" + a + "\",\"to\":\"" + b + "\",\"amount\":" + amount + "}"))
                    .andExpect(status().isBadRequest());
        }
        assertThat(balance(a)).isEqualTo(1000);
        assertThat(balance(b)).isZero();
    }

    @Test
    void aStringAmountIsRefused() throws Exception {
        UUID a = funded(1000);
        UUID b = funded(0);
        mvc.perform(post("/api/transfers").header("Idempotency-Key", "str-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"from\":\"" + a + "\",\"to\":\"" + b + "\",\"amount\":\"10\"}"))
                .andExpect(status().isBadRequest());
        assertThat(balance(a)).isEqualTo(1000);
    }
}
