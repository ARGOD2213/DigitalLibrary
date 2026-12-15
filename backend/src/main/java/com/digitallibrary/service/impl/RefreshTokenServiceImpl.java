package com.digitallibrary.service.impl;

import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.RefreshToken;
import com.digitallibrary.entity.RefreshToken.RevokedReason;
import com.digitallibrary.exception.AuthenticationException;
import com.digitallibrary.repository.RefreshTokenRepository;
import com.digitallibrary.service.RefreshTokenService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

@Service
public class RefreshTokenServiceImpl implements RefreshTokenService {

    private static final Logger log = LoggerFactory.getLogger(RefreshTokenServiceImpl.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final RefreshTokenRepository refreshTokenRepository;
    private final Clock clock;

    @Value("${app.jwt.refresh-expiration-days:7}")
    private int refreshExpirationDays;

    @Autowired
    public RefreshTokenServiceImpl(RefreshTokenRepository refreshTokenRepository) {
        this(refreshTokenRepository, Clock.systemDefaultZone());
    }

    RefreshTokenServiceImpl(RefreshTokenRepository refreshTokenRepository, Clock clock) {
        this.refreshTokenRepository = refreshTokenRepository;
        this.clock = clock;
    }

    @Override
    @Transactional
    public IssuedRefreshToken createRefreshToken(AppUser user) {
        return issue(user, UUID.randomUUID().toString());
    }

    /**
     * noRollbackFor is essential: on reuse/expiry we revoke rows and then throw to
     * return 401. Without it the exception would roll back the revocation and a
     * stolen token family would stay alive.
     */
    @Override
    @Transactional(noRollbackFor = AuthenticationException.class)
    public IssuedRefreshToken rotateRefreshToken(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            throw new AuthenticationException("Invalid refresh token.");
        }
        // Row lock (SELECT ... FOR UPDATE): two refreshes with the same token run one after
        // the other, so only the first can rotate it; the second looks like a replay.
        RefreshToken existing = refreshTokenRepository.findByTokenForUpdate(hash(rawToken))
                .orElseThrow(() -> new AuthenticationException("Invalid refresh token."));
        LocalDateTime now = LocalDateTime.now(clock);

        if (existing.isRevoked()) {
            // A token that was already swapped for a newer one is being used again: someone
            // copied it. We cannot tell thief from owner, so the whole family is revoked.
            if (existing.getRevokedReason() == RevokedReason.ROTATED) {
                int revoked = refreshTokenRepository.revokeFamily(
                        existing.getFamilyId(), RevokedReason.REUSE_DETECTED, now);
                log.warn("SECURITY: refresh token reuse detected for user id={} family={}; revoked {} active token(s)",
                        existing.getUser().getId(), existing.getFamilyId(), revoked);
                throw new AuthenticationException("Refresh token reuse detected. Please log in again.");
            }
            throw new AuthenticationException("Refresh token was revoked. Please log in again.");
        }

        if (existing.isExpired(now)) {
            existing.revoke(RevokedReason.EXPIRED);
            throw new AuthenticationException("Refresh token has expired. Please log in again.");
        }

        IssuedRefreshToken next = issue(existing.getUser(), existing.getFamilyId());
        existing.revoke(RevokedReason.ROTATED);
        existing.setReplacedByToken(next.entity().getToken());
        return next;
    }

    @Override
    @Transactional
    public void logout(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return;
        }
        Optional<RefreshToken> token = refreshTokenRepository.findByToken(hash(rawToken));
        if (token.isPresent()) {
            // Revoke the whole family, not just this token: it ends the session on this device.
            refreshTokenRepository.revokeFamily(token.get().getFamilyId(), RevokedReason.LOGOUT,
                    LocalDateTime.now(clock));
        }
    }

    @Override
    @Transactional
    public int revokeUserTokens(Long userId) {
        if (userId == null) {
            return 0;
        }
        return refreshTokenRepository.revokeAllByUserId(userId, RevokedReason.LOGOUT_ALL, LocalDateTime.now(clock));
    }

    /** Housekeeping: rows past expiry (plus a grace period for reuse detection) are deleted daily. */
    @Scheduled(cron = "${app.jwt.refresh-cleanup-cron:0 30 3 * * *}")
    @Transactional
    public void purgeExpired() {
        int deleted = refreshTokenRepository.deleteExpiredBefore(LocalDateTime.now(clock).minusDays(1));
        if (deleted > 0) {
            log.info("Purged {} expired refresh token(s)", deleted);
        }
    }

    /**
     * Creates a random 256-bit token. The client gets the raw value once; the database
     * stores only its SHA-256 hash, so a leaked table does not contain usable tokens.
     */
    private IssuedRefreshToken issue(AppUser user, String familyId) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);

        RefreshToken token = new RefreshToken();
        token.setUser(user);
        token.setToken(hash(raw));
        token.setFamilyId(familyId);
        token.setExpiresAt(LocalDateTime.now(clock).plusDays(refreshExpirationDays));
        token.setRevoked(false);
        return new IssuedRefreshToken(raw, refreshTokenRepository.save(token));
    }

    static String hash(String rawToken) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(rawToken.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
