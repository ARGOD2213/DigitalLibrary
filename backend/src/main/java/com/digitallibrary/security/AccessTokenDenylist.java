package com.digitallibrary.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Redis deny-list of access tokens that were logged out before they expired.
 *
 * <p>An access JWT is stateless: once signed it is valid until "exp". To revoke one early,
 * logout stores its id (jti claim) here as key {@code jwt:denylist:<jti>} with a TTL equal
 * to the token's remaining lifetime. After that the token would be expired anyway, so Redis
 * cleans the key up by itself and the list never grows without bound.
 * {@link JwtAuthenticationFilter} checks this list on every authenticated request.
 *
 * <p><b>Redis down - fail open by default.</b> If Redis cannot be reached, {@link #isDenied}
 * answers "not denied" and logs a warning. Why: access tokens live only 15 minutes, logout
 * also revokes the refresh token in PostgreSQL (so the session cannot be extended), and the
 * rest of the app (cache, rate limiter) is built to keep working during a Redis outage.
 * Failing closed would log out every user whenever Redis blips. The worst case of failing
 * open is that a token logged out during the outage keeps working until it expires.
 * Deployments that prefer the opposite trade-off set {@code app.jwt.denylist.fail-closed=true}:
 * then every bearer token is rejected (401) while Redis is unreachable.
 *
 * <p>After a Redis failure the check is skipped for {@link #REDIS_BACKOFF_MILLIS} (same idea as
 * RedisFallbackRateLimiter), so during an outage each request does not wait for a Redis timeout.
 */
@Component
public class AccessTokenDenylist {

    private static final Logger log = LoggerFactory.getLogger(AccessTokenDenylist.class);
    private static final String KEY_PREFIX = "jwt:denylist:";
    static final long REDIS_BACKOFF_MILLIS = 30_000L;

    private final StringRedisTemplate redisTemplate;
    private final boolean failClosed;
    /** Until this time (epoch millis) Redis is assumed down and not asked. */
    private volatile long redisRetryAt = 0L;

    public AccessTokenDenylist(StringRedisTemplate redisTemplate,
                               @Value("${app.jwt.denylist.fail-closed:false}") boolean failClosed) {
        this.redisTemplate = redisTemplate;
        this.failClosed = failClosed;
    }

    /** Revokes the token with this id for the rest of its lifetime. */
    public void deny(String tokenId, Duration remainingLifetime) {
        if (tokenId == null || remainingLifetime.isZero() || remainingLifetime.isNegative()) {
            return;   // no id (old token) or already expired: nothing to revoke
        }
        try {
            redisTemplate.opsForValue().set(KEY_PREFIX + tokenId, "1", remainingLifetime);
        } catch (RuntimeException e) {
            // Logout still succeeds: the refresh token is revoked in PostgreSQL, and this
            // access token dies on its own within its (short) remaining lifetime.
            log.error("Could not deny-list access token {} (Redis unavailable): {}", tokenId, e.getMessage());
        }
    }

    /** True if the token was logged out. See the class comment for the Redis-down behaviour. */
    public boolean isDenied(String tokenId) {
        if (tokenId == null) {
            return false;
        }
        if (System.currentTimeMillis() < redisRetryAt) {
            return answerWhileRedisIsDown();
        }
        try {
            return Boolean.TRUE.equals(redisTemplate.hasKey(KEY_PREFIX + tokenId));
        } catch (RuntimeException e) {
            redisRetryAt = System.currentTimeMillis() + REDIS_BACKOFF_MILLIS;
            log.warn("Redis unavailable ({}); deny-list check is {} for the next {} ms",
                    e.getClass().getSimpleName(), failClosed ? "rejecting tokens" : "skipped", REDIS_BACKOFF_MILLIS);
            return answerWhileRedisIsDown();
        }
    }

    /** fail-closed: treat every token as denied (401). fail-open: treat none as denied. */
    private boolean answerWhileRedisIsDown() {
        return failClosed;
    }
}
