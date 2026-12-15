package com.digitallibrary.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Redis deny-list of access tokens that were logged out before they expired.
 *
 * <p>An access JWT is stateless: once signed it is valid until "exp". Two Redis keys let us
 * revoke tokens early; {@link JwtAuthenticationFilter} checks both on every authenticated
 * request (one MGET round trip):
 * <ul>
 *   <li>{@code jwt:denylist:<jti>} - written by logout: this one token is dead.
 *       TTL = the token's remaining lifetime.</li>
 *   <li>{@code jwt:revoked-before:<email>} = epoch second - written by logout-all: every token
 *       of this user issued before that second is dead (other devices too).
 *       TTL = the full access-token lifetime, because after that every older token has
 *       expired anyway.</li>
 * </ul>
 * Because of the TTLs Redis cleans the keys up by itself and the list never grows without bound.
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
    private static final String TOKEN_KEY_PREFIX = "jwt:denylist:";
    private static final String USER_CUTOFF_KEY_PREFIX = "jwt:revoked-before:";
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

    /** Logout: revokes the token with this id for the rest of its lifetime. */
    public void deny(String tokenId, Duration remainingLifetime) {
        if (tokenId == null || remainingLifetime.isZero() || remainingLifetime.isNegative()) {
            return;   // no id (old token) or already expired: nothing to revoke
        }
        writeKey(TOKEN_KEY_PREFIX + tokenId, "1", remainingLifetime);
    }

    /**
     * Logout-all: revokes every token of this user issued before {@code cutoff}.
     * JWT "iat" has whole-second precision, so a token issued in the same second as the
     * cutoff is NOT revoked by this key; the caller's own token is revoked by its jti.
     */
    public void denyAllIssuedBefore(String email, Instant cutoff, Duration accessTokenLifetime) {
        writeKey(USER_CUTOFF_KEY_PREFIX + email, String.valueOf(cutoff.getEpochSecond()), accessTokenLifetime);
    }

    /** True if the token was logged out. See the class comment for the Redis-down behaviour. */
    public boolean isDenied(String tokenId, String email, Instant issuedAt) {
        if (System.currentTimeMillis() < redisRetryAt) {
            return answerWhileRedisIsDown();
        }
        List<String> keys = new ArrayList<>();
        keys.add(TOKEN_KEY_PREFIX + tokenId);
        keys.add(USER_CUTOFF_KEY_PREFIX + email);
        try {
            List<String> values = redisTemplate.opsForValue().multiGet(keys);
            if (values == null) {
                return false;
            }
            boolean tokenLoggedOut = tokenId != null && values.get(0) != null;
            boolean issuedBeforeLogoutAll = false;
            String cutoffSecond = values.get(1);
            if (cutoffSecond != null && issuedAt != null) {
                issuedBeforeLogoutAll = issuedAt.getEpochSecond() < Long.parseLong(cutoffSecond);
            }
            return tokenLoggedOut || issuedBeforeLogoutAll;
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

    private void writeKey(String key, String value, Duration ttl) {
        try {
            redisTemplate.opsForValue().set(key, value, ttl);
        } catch (RuntimeException e) {
            // Logout still succeeds: the refresh tokens are revoked in PostgreSQL, and the
            // access tokens die on their own within their (short) remaining lifetime.
            log.error("Could not write deny-list key {} (Redis unavailable): {}", key, e.getMessage());
        }
    }
}
