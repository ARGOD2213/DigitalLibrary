package com.digitallibrary.ratelimit;

import com.digitallibrary.BaseIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class RedisFallbackRateLimiterIntegrationTest extends BaseIntegrationTest {

    @Test
    void redisCounter_isSharedAcrossLimiterInstances() {
        // Two limiter instances = two backend replicas sharing one Redis.
        RateLimiter replica1 = new RedisFallbackRateLimiter(redisTemplate, Clock.systemUTC(), Duration.ofSeconds(30));
        RateLimiter replica2 = new RedisFallbackRateLimiter(redisTemplate, Clock.systemUTC(), Duration.ofSeconds(30));

        assertThat(replica1.tryAcquire("ip:1.2.3.4", 3).allowed()).isTrue();
        assertThat(replica2.tryAcquire("ip:1.2.3.4", 3).allowed()).isTrue();
        assertThat(replica1.tryAcquire("ip:1.2.3.4", 3).allowed()).isTrue();

        RateLimiter.Decision fourth = replica2.tryAcquire("ip:1.2.3.4", 3);
        assertThat(fourth.allowed()).isFalse();
        assertThat(fourth.backend()).isEqualTo("redis");
        assertThat(fourth.retryAfterSec()).isBetween(1L, 60L);

        // Other clients have their own budget.
        assertThat(replica1.tryAcquire("ip:5.6.7.8", 3).allowed()).isTrue();
        // Window keys expire on their own.
        assertThat(redisTemplate.getExpire(redisTemplate.keys("rl:ip:1.2.3.4:*").iterator().next())).isPositive();
    }

    @Test
    void redisDown_fallsBackToLocalLimiter_thatStillLimits() {
        LettuceConnectionFactory dead = new LettuceConnectionFactory("localhost", 1);
        dead.afterPropertiesSet();
        dead.start();
        StringRedisTemplate deadTemplate = new StringRedisTemplate(dead);
        RedisFallbackRateLimiter limiter = new RedisFallbackRateLimiter(deadTemplate, Clock.systemUTC(), Duration.ofSeconds(30));
        try {
            RateLimiter.Decision first = limiter.tryAcquire("ip:9.9.9.9", 2);
            assertThat(first.allowed()).isTrue();
            assertThat(first.backend()).isEqualTo("local");
            assertThat(limiter.isInFallback()).isTrue();

            assertThat(limiter.tryAcquire("ip:9.9.9.9", 2).allowed()).isTrue();
            RateLimiter.Decision third = limiter.tryAcquire("ip:9.9.9.9", 2);
            assertThat(third.allowed()).isFalse();
            assertThat(third.retryAfterSec()).isPositive();
        } finally {
            dead.destroy();
        }
    }
}
