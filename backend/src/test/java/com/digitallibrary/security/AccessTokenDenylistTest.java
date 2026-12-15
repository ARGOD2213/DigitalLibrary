package com.digitallibrary.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Deny-list rules and its behaviour when Redis is unreachable, for both settings of fail-closed. */
class AccessTokenDenylistTest {

    private static final Instant ISSUED_AT = Instant.ofEpochSecond(1_000_000);

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(values);
    }

    @Test
    void tokenOnTheDenyList_isDenied_otherTokensAreNot() {
        when(values.multiGet(anyList())).thenReturn(Arrays.asList("1", null));
        assertThat(new AccessTokenDenylist(redis, false).isDenied("jti", "a@x.com", ISSUED_AT)).isTrue();

        when(values.multiGet(anyList())).thenReturn(Arrays.asList(null, null));
        assertThat(new AccessTokenDenylist(redis, false).isDenied("jti", "a@x.com", ISSUED_AT)).isFalse();
    }

    @Test
    void logoutAllCutoff_deniesOnlyTokensIssuedBeforeIt() {
        String cutoff = String.valueOf(ISSUED_AT.getEpochSecond());
        when(values.multiGet(anyList())).thenReturn(Arrays.asList(null, cutoff));
        AccessTokenDenylist denylist = new AccessTokenDenylist(redis, false);

        assertThat(denylist.isDenied("old", "a@x.com", ISSUED_AT.minusSeconds(1))).isTrue();
        assertThat(denylist.isDenied("same-second", "a@x.com", ISSUED_AT)).isFalse();
        assertThat(denylist.isDenied("new", "a@x.com", ISSUED_AT.plusSeconds(5))).isFalse();
    }

    @Test
    void redisDown_failOpen_tokenIsAccepted() {
        when(values.multiGet(anyList())).thenThrow(new RedisConnectionFailureException("down"));

        assertThat(new AccessTokenDenylist(redis, false).isDenied("jti", "a@x.com", ISSUED_AT)).isFalse();
    }

    @Test
    void redisDown_failClosed_tokenIsRejected() {
        when(values.multiGet(anyList())).thenThrow(new RedisConnectionFailureException("down"));

        assertThat(new AccessTokenDenylist(redis, true).isDenied("jti", "a@x.com", ISSUED_AT)).isTrue();
    }

    @Test
    void afterARedisFailure_redisIsNotAskedAgainForAWhile() {
        when(values.multiGet(anyList())).thenThrow(new RedisConnectionFailureException("down"));
        AccessTokenDenylist denylist = new AccessTokenDenylist(redis, false);

        denylist.isDenied("first", "a@x.com", ISSUED_AT);
        denylist.isDenied("second", "a@x.com", ISSUED_AT);
        denylist.isDenied("third", "a@x.com", ISSUED_AT);

        // Only the first call waited for Redis; the next ones answer at once (no timeout per request).
        verify(values, times(1)).multiGet(anyList());
    }

    @Test
    void redisDown_duringLogout_doesNotThrow() {
        doThrow(new RedisConnectionFailureException("down"))
                .when(values).set(anyString(), anyString(), any(Duration.class));
        AccessTokenDenylist denylist = new AccessTokenDenylist(redis, false);

        assertThatCode(() -> denylist.deny("jti", Duration.ofMinutes(5))).doesNotThrowAnyException();
        assertThatCode(() -> denylist.denyAllIssuedBefore("a@x.com", ISSUED_AT, Duration.ofMinutes(15)))
                .doesNotThrowAnyException();
    }

    @Test
    void deny_usesTheRemainingLifetimeAsTtl_andSkipsExpiredOrIdLessTokens() {
        AccessTokenDenylist denylist = new AccessTokenDenylist(redis, false);

        denylist.deny("abc", Duration.ofMinutes(7));
        denylist.deny("expired", Duration.ZERO);
        denylist.deny(null, Duration.ofMinutes(7));

        verify(values).set(eq("jwt:denylist:abc"), eq("1"), eq(Duration.ofMinutes(7)));
        verify(values, never()).set(eq("jwt:denylist:expired"), anyString(), any(Duration.class));
        verify(values, never()).set(eq("jwt:denylist:null"), anyString(), any(Duration.class));
    }
}
