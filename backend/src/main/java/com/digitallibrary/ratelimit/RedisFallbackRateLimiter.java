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

    /**
     * INCR and PEXPIRE in one Lua script, so they run atomically inside Redis. With two
     * separate commands a crash between them could leave a counter that never expires.
     */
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

    /**
     * Fixed window: all requests in the same clock minute share one counter key,
     * e.g. "rl:api:10.0.0.7:29433012". The key expires a little after its minute ends.
     */
    private Decision redisDecision(String key, int limit, long nowMillis) {
        long minuteNumber = nowMillis / 60_000L;
        long minuteEndsAtMillis = (minuteNumber + 1) * 60_000L;
        String redisKey = "rl:" + key + ":" + minuteNumber;

        Long requestCount = redis.execute(INCR_WITH_TTL, List.of(redisKey), String.valueOf(61_000L));
        if (requestCount == null) {
            throw new IllegalStateException("Redis returned no counter");
        }

        boolean allowed = requestCount <= limit;
        long remaining = Math.max(0, limit - requestCount);
        long retryAfterSeconds = 0;
        if (!allowed) {
            long millisUntilNextMinute = minuteEndsAtMillis - nowMillis;
            retryAfterSeconds = Math.max(1, (millisUntilNextMinute + 999) / 1000); // round up to whole seconds
        }
        return new Decision(allowed, remaining, retryAfterSeconds, "redis");
    }

    /** Fallback: an in-memory token bucket per key (this instance only), same budget per minute. */
    private Decision localDecision(String key, int limit) {
        Bucket bucket = localBuckets.computeIfAbsent(key + "|" + limit, ignored -> newBucket(limit));
        ConsumptionProbe probe = bucket.tryConsumeAndReturnRemaining(1);

        long retryAfterSeconds = 0;
        if (!probe.isConsumed()) {
            retryAfterSeconds = Math.max(1, TimeUnit.NANOSECONDS.toSeconds(probe.getNanosToWaitForRefill()));
        }
        return new Decision(probe.isConsumed(), probe.getRemainingTokens(), retryAfterSeconds, "local");
    }

    private static Bucket newBucket(int limitPerMinute) {
        Bandwidth perMinute = Bandwidth.classic(limitPerMinute, Refill.greedy(limitPerMinute, Duration.ofMinutes(1)));
        return Bucket.builder().addLimit(perMinute).build();
    }

    /** Visible for tests and metrics: true while Redis is being bypassed. */
    public boolean isInFallback() {
        return redis == null || clock.millis() < redisRetryAt;
    }
}
