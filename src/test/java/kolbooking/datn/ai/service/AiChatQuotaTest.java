package kolbooking.datn.ai.service;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class AiChatQuotaTest {
    @Test void oneBrandCannotConsumeAnotherBrandsQuotaAndWindowExpires() {
        var clock = new AtomicLong(0);
        var quota = new AiChatQuota(clock::get);
        for (int i = 0; i < AiChatQuota.LIMIT; i++) assertThat(quota.tryConsume(1L)).isTrue();
        assertThat(quota.tryConsume(1L)).isFalse();
        assertThat(quota.tryConsume(2L)).isTrue();
        clock.set(Duration.ofMinutes(1).toNanos());
        assertThat(quota.tryConsume(1L)).isTrue();
    }
}
