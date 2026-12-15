package com.digitallibrary.ratelimit;

import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import io.github.bucket4j.Refill;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Distributed fixed-window rate limiter on Redis with an in-memory fallback.
 *
 * <p><b>Normal path:</b> one atomic Lua call per request does {@code INCR} on
 * {@code rl:<key>:<minute>} and sets a TTL on first use, so every backend instance
 * shares the same counter.
 *
 * <p><b>Redis outage:</b> the limiter does not fail closed (that would turn a cache
 * outage into a full API outage) and does not fail fully open (that would remove
 * brute-force protection). It falls back to a per-instance Bucket4j token bucket with
 * the same per-minute budget, and stops calling Redis for a short back-off period so
 * requests don't each pay a connection timeout.
 */
public class RedisFallbackRateLimiter implements RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RedisFallbackRateLimiter.class);

    static final RedisScript<Long> INCR_WITH_TTL = new DefaultRedisScript<>(
            "local c = redis.call('INCR', KEYS[1]) "
                    + "if c == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end "
                    + "return c", Long.class);

    private final StringRedisTemplate redis;           // null when Redis is not configured
    private final Clock clock;
    private final long redisBackoffMillis;
    private final Map<String, Bucket> localBuckets = new ConcurrentHashMap<>();
    private volatile long redisRetryAt = 0L;

    public RedisFallbackRateLimiter(StringRedisTemplate redis, Clock clock, Duration redisBackoff) {
        this.redis = redis;
        this.clock = clock;
        this.redisBackoffMillis = redisBackoff.toMillis();
    }

    @Override
    public Decision tryAcquire(String key, int limitPerMinute) {
        long now = clock.millis();
        if (redis != null && now >= redisRetryAt) {
            try {
                return redisDecision(key, limitPerMinute, now);
            } catch (RuntimeException e) {
                redisRetryAt = now + redisBackoffMillis;
                log.warn("Rate limiter: Redis unavailable ({}); using in-memory limits for {} ms",
                        e.getClass().getSimpleName(), redisBackoffMillis);
            }
        }
        return localDecision(key, limitPerMinute);
    }

    private Decision redisDecision(String key, int limit, long now) {
        long window = now / 60_000L;
        long windowEndsAt = (window + 1) * 60_000L;
        String redisKey = "rl:" + key + ":" + window;
        Long count = redis.execute(INCR_WITH_TTL, List.of(redisKey), String.valueOf(61_000L));
        if (count == null) {
            throw new IllegalStateException("Redis returned no counter");
        }
        boolean allowed = count <= limit;
        long retryAfter = Math.max(1, (windowEndsAt - now + 999) / 1000);
        return new Decision(allowed, Math.max(0, limit - count), allowed ? 0 : retryAfter, "redis");
    }

    private Decision localDecision(String key, int limit) {
        Bucket bucket = localBuckets.computeIfAbsent(key + "|" + limit, k -> Bucket.builder()
                .addLimit(Bandwidth.classic(limit, Refill.greedy(limit, Duration.ofMinutes(1))))
                .build());
        ConsumptionProbe probe = bucket.tryConsumeAndReturnRemaining(1);
        long retryAfter = probe.isConsumed() ? 0
                : Math.max(1, TimeUnit.NANOSECONDS.toSeconds(probe.getNanosToWaitForRefill()));
        return new Decision(probe.isConsumed(), probe.getRemainingTokens(), retryAfter, "local");
    }

    /** Visible for tests and metrics: true while Redis is being bypassed. */
    public boolean isInFallback() {
        return redis == null || clock.millis() < redisRetryAt;
    }
}
