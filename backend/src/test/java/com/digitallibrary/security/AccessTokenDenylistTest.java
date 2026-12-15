package com.digitallibrary.security;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The deny-list's behaviour when Redis is unreachable, for both settings of fail-closed. */
class AccessTokenDenylistTest {

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    @Test
    void redisDown_failOpen_tokenIsAccepted() {
        when(redis.hasKey(anyString())).thenThrow(new RedisConnectionFailureException("down"));

        assertThat(new AccessTokenDenylist(redis, false).isDenied("some-jti")).isFalse();
    }

    @Test
    void redisDown_failClosed_tokenIsRejected() {
        when(redis.hasKey(anyString())).thenThrow(new RedisConnectionFailureException("down"));

        assertThat(new AccessTokenDenylist(redis, true).isDenied("some-jti")).isTrue();
    }

    @Test
    void afterARedisFailure_redisIsNotAskedAgainForAWhile() {
        when(redis.hasKey(anyString())).thenThrow(new RedisConnectionFailureException("down"));
        AccessTokenDenylist denylist = new AccessTokenDenylist(redis, false);

        denylist.isDenied("first");
        denylist.isDenied("second");
        denylist.isDenied("third");

        // Only the first call waited for Redis; the next ones answer at once (no timeout per request).
        verify(redis, times(1)).hasKey(anyString());
    }

    @SuppressWarnings("unchecked")
    @Test
    void redisDown_duringLogout_doesNotThrow() {
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        doThrow(new RedisConnectionFailureException("down"))
                .when(values).set(anyString(), anyString(), any(Duration.class));

        assertThatCode(() -> new AccessTokenDenylist(redis, false).deny("some-jti", Duration.ofMinutes(5)))
                .doesNotThrowAnyException();
    }

    @SuppressWarnings("unchecked")
    @Test
    void deny_usesTheRemainingLifetimeAsTtl_andSkipsExpiredOrIdLessTokens() {
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        AccessTokenDenylist denylist = new AccessTokenDenylist(redis, false);

        denylist.deny("abc", Duration.ofMinutes(7));
        denylist.deny("expired", Duration.ZERO);
        denylist.deny(null, Duration.ofMinutes(7));

        verify(values).set(eq("jwt:denylist:abc"), eq("1"), eq(Duration.ofMinutes(7)));
        verify(values, never()).set(eq("jwt:denylist:expired"), anyString(), any(Duration.class));
        assertThat(denylist.isDenied(null)).isFalse();
    }
}
