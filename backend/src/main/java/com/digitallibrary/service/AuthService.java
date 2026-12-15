package com.digitallibrary.service;

import com.digitallibrary.dto.AuthResponse;
import com.digitallibrary.dto.LoginRequest;
import com.digitallibrary.dto.RegisterRequest;
import com.digitallibrary.dto.TokenRefreshResponse;
import com.digitallibrary.dto.UserResponse;

/**
 * Account and session logic behind /api/auth: register, login, refresh, logout.
 * Short-lived JWT access tokens come from JwtService; long-lived refresh tokens
 * (rotation + reuse detection) come from RefreshTokenService.
 */
public interface AuthService {

    /** Creates a ROLE_USER account. Duplicate email or username is rejected. */
    UserResponse register(RegisterRequest request);

    /** Checks email + password and returns an access token and a new refresh token. */
    AuthResponse login(LoginRequest request);

    /** Swaps a refresh token for a new access token + new refresh token (rotation). */
    TokenRefreshResponse refresh(String refreshToken);

    /** Ends the session the refresh token belongs to; unknown or empty tokens are ignored. */
    void logout(String refreshToken);

    /** Ends every session of the user; returns how many refresh tokens were revoked. */
    int logoutAll(String userEmail);
}
