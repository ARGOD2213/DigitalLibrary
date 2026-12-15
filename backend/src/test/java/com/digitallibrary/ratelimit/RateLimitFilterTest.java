package com.digitallibrary.ratelimit;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Clock;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitFilterTest {

    /** No Redis: exercises the in-memory path deterministically. */
    private final RateLimitFilter filter = new RateLimitFilter(
            new RedisFallbackRateLimiter(null, Clock.systemUTC(), Duration.ofSeconds(30)), true, 3, 1);

    private MockHttpServletResponse call(String method, String uri, String remoteAddr) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
        request.setRemoteAddr(remoteAddr);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }

    @Test
    void exceedingBudget_returns429_withRetryAfter() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertThat(call("GET", "/api/books", "203.0.113.5").getStatus()).isEqualTo(200);
        }
        MockHttpServletResponse limited = call("GET", "/api/books", "203.0.113.5");
        assertThat(limited.getStatus()).isEqualTo(429);
        assertThat(limited.getHeader("Retry-After")).isNotBlank();
        assertThat(limited.getHeader("X-RateLimit-Remaining")).isEqualTo("0");
        assertThat(limited.getContentAsString()).contains("Too many requests");

        // a different client is unaffected
        assertThat(call("GET", "/api/books", "203.0.113.6").getStatus()).isEqualTo(200);
    }

    @Test
    void credentialEndpoints_haveStricterSeparateBudget() throws Exception {
        assertThat(call("POST", "/api/auth/login", "198.51.100.7").getStatus()).isEqualTo(200);
        assertThat(call("POST", "/api/auth/login", "198.51.100.7").getStatus()).isEqualTo(429);
        // general API budget for the same IP is untouched
        assertThat(call("GET", "/api/books", "198.51.100.7").getStatus()).isEqualTo(200);
    }

    @Test
    void healthAndWebhooks_areNeverLimited() throws Exception {
        for (int i = 0; i < 10; i++) {
            assertThat(call("GET", "/api/health", "192.0.2.1").getStatus()).isEqualTo(200);
            assertThat(call("POST", "/api/payments/webhook/stripe", "192.0.2.1").getStatus()).isEqualTo(200);
        }
    }

    @Test
    void spoofedForwardedFor_fromPublicPeer_doesNotBypassLimit() throws Exception {
        for (int i = 0; i < 3; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/books");
            req.setRemoteAddr("203.0.113.50");
            req.addHeader("X-Forwarded-For", "10.0.0." + i);
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertThat(res.getStatus()).isEqualTo(200);
        }
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/books");
        req.setRemoteAddr("203.0.113.50");
        req.addHeader("X-Forwarded-For", "10.0.0.99");
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(req, res, new MockFilterChain());
        assertThat(res.getStatus()).isEqualTo(429);
    }
}
