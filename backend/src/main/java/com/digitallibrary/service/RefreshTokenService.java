package com.digitallibrary.service;

import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.RefreshToken;

/**
 * Opaque refresh tokens with rotation and reuse detection.
 *
 * <p>Every refresh revokes the presented token and issues a new one in the same
 * family. Presenting a token that was already rotated means it was copied
 * (stolen) or replayed, so the whole family is revoked and the user must log in
 * again on that device.
 */
public interface RefreshTokenService {

    /** Starts a new token family for a fresh login. */
    IssuedRefreshToken createRefreshToken(AppUser user);

    /** Rotates {@code rawToken}; throws AuthenticationException (401) if it is not usable. */
    IssuedRefreshToken rotateRefreshToken(String rawToken);

    /** Ends the session the token belongs to (revokes its family). Unknown tokens are ignored. */
    void logout(String rawToken);

    /** Ends every session of the user (all families). */
    int revokeUserTokens(Long userId);

    /** The raw token is returned to the client exactly once; only its hash is stored. */
    record IssuedRefreshToken(String rawToken, RefreshToken entity) {
        public AppUser user() {
            return entity.getUser();
        }
    }
}
