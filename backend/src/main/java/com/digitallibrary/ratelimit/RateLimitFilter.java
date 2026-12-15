package com.digitallibrary.ratelimit;

import com.digitallibrary.web.ClientIpResolver;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.Set;

/**
 * Per-client-IP rate limiting in front of the API.
 *
 * <p>Two budgets: a general one for every /api request and a stricter one for
 * credential endpoints (login, register, OTP) to slow down password guessing.
 * Health checks and payment-gateway webhooks are never limited.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    private static final Set<String> CREDENTIAL_PATHS = Set.of(
            "/api/auth/login", "/api/auth/register",
            "/api/otps/send", "/api/otps/verify", "/api/otps/resend");

    private final RateLimiter rateLimiter;
    private final boolean enabled;
    private final int requestsPerMinute;
    private final int authRequestsPerMinute;

    @Autowired
    public RateLimitFilter(ObjectProvider<StringRedisTemplate> redisTemplate,
                           @Value("${app.rate-limit.enabled:true}") boolean enabled,
                           @Value("${app.rate-limit.requests-per-minute:60}") int requestsPerMinute,
                           @Value("${app.rate-limit.auth-requests-per-minute:10}") int authRequestsPerMinute) {
        this(new RedisFallbackRateLimiter(redisTemplate.getIfAvailable(), Clock.systemUTC(), Duration.ofSeconds(30)),
                enabled, requestsPerMinute, authRequestsPerMinute);
    }

    public RateLimitFilter(RateLimiter rateLimiter, boolean enabled, int requestsPerMinute, int authRequestsPerMinute) {
        this.rateLimiter = rateLimiter;
        this.enabled = enabled;
        this.requestsPerMinute = requestsPerMinute;
        this.authRequestsPerMinute = authRequestsPerMinute;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return !enabled
                || !path.startsWith("/api/")
                || path.startsWith("/api/health")
                || path.startsWith("/api/payments/webhook/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String clientIp = ClientIpResolver.resolve(request);
        boolean credentialEndpoint = CREDENTIAL_PATHS.contains(request.getRequestURI());
        String key = (credentialEndpoint ? "auth:" : "api:") + clientIp;
        int limit = credentialEndpoint ? authRequestsPerMinute : requestsPerMinute;

        RateLimiter.Decision decision = rateLimiter.tryAcquire(key, limit);
        response.setHeader("X-RateLimit-Limit", String.valueOf(limit));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(decision.remaining()));

        if (decision.allowed()) {
            filterChain.doFilter(request, response);
            return;
        }
        log.warn("Rate limit exceeded for {} on {} ({} limiter)", clientIp, request.getRequestURI(), decision.backend());
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setHeader("Retry-After", String.valueOf(decision.retryAfterSec()));
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(
                "{\"success\":false,\"message\":\"Too many requests. Please slow down.\",\"data\":null}");
    }
}
