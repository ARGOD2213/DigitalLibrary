package com.digitallibrary.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

@Service
public class JwtService {

    @Value("${app.jwt.secret}")
    private String jwtSecret;

    @Value("${app.jwt.expiration-ms}")
    private long jwtExpirationMs;

    public String generateToken(UserDetails userDetails) {
        Date now = new Date();
        Date expiresAt = new Date(now.getTime() + jwtExpirationMs);

        return Jwts.builder()
                // jti = a random id per token. Logout puts this id on the Redis deny-list
                // (AccessTokenDenylist), which is how one token is revoked before it expires.
                .id(UUID.randomUUID().toString())
                .subject(userDetails.getUsername())
                .issuedAt(now)
                .expiration(expiresAt)
                .signWith(getSigningKey())
                .compact();
    }

    public String extractEmail(String token) {
        return extractClaims(token).getSubject();
    }

    /** The token's jti claim, or null for a token issued before ids were added. */
    public String extractTokenId(String token) {
        return extractClaims(token).getId();
    }

    /** When the token was issued ("iat", whole seconds). */
    public Instant extractIssuedAt(String token) {
        Date issuedAt = extractClaims(token).getIssuedAt();
        if (issuedAt == null) {
            return null;
        }
        return issuedAt.toInstant();
    }

    /** The configured lifetime of every new access token (15 minutes by default). */
    public Duration accessTokenLifetime() {
        return Duration.ofMillis(jwtExpirationMs);
    }

    /** Time left until the token expires (zero if it already has). Used as the deny-list TTL. */
    public Duration remainingLifetime(String token) {
        long millisLeft = extractClaims(token).getExpiration().getTime() - System.currentTimeMillis();
        if (millisLeft <= 0) {
            return Duration.ZERO;
        }
        return Duration.ofMillis(millisLeft);
    }

    public boolean isTokenValid(String token, UserDetails userDetails) {
        String email = extractEmail(token);
        return email.equals(userDetails.getUsername()) && !isExpired(token);
    }

    private boolean isExpired(String token) {
        return extractClaims(token).getExpiration().before(new Date());
    }

    private Claims extractClaims(String token) {
        return Jwts.parser()
                .verifyWith(getSigningKey())
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    private SecretKey getSigningKey() {
        return Keys.hmacShaKeyFor(jwtSecret.getBytes(StandardCharsets.UTF_8));
    }
}
