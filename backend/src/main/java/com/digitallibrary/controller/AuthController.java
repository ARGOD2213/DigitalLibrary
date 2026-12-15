package com.digitallibrary.controller;

import com.digitallibrary.audit.Audited;
import com.digitallibrary.dto.ApiResponse;
import com.digitallibrary.dto.AuthResponse;
import com.digitallibrary.dto.LoginRequest;
import com.digitallibrary.dto.LogoutRequest;
import com.digitallibrary.dto.RegisterRequest;
import com.digitallibrary.dto.TokenRefreshRequest;
import com.digitallibrary.dto.TokenRefreshResponse;
import com.digitallibrary.dto.UserResponse;
import com.digitallibrary.service.AuthService;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;

/**
 * Public account endpoints (register, login, refresh, logout) plus logout-all.
 * /api/auth/** is permitAll in SecurityConfig; logout-all adds @PreAuthorize itself.
 * All business logic lives in AuthService.
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/register")
    @Audited(action = "USER_REGISTER", entity = "User")
    public ApiResponse<UserResponse> register(@Valid @RequestBody RegisterRequest request) {
        UserResponse user = authService.register(request);
        return ApiResponse.success("Account created successfully", user);
    }

    @PostMapping("/login")
    @Audited(action = "USER_LOGIN", entity = "User")
    public ApiResponse<AuthResponse> login(@Valid @RequestBody LoginRequest loginRequest) {
        AuthResponse tokens = authService.login(loginRequest);
        return ApiResponse.success("Login successful", tokens);
    }

    @PostMapping("/refresh")
    public ApiResponse<TokenRefreshResponse> refreshToken(@Valid @RequestBody TokenRefreshRequest request) {
        TokenRefreshResponse tokens = authService.refresh(request.getRefreshToken());
        return ApiResponse.success("Token refreshed successfully", tokens);
    }

    /**
     * Ends this device's session by revoking the refresh-token family. Always answers
     * 200 so the endpoint cannot be used to probe which tokens exist. The short-lived
     * access token stays valid until it expires (stateless JWT trade-off).
     */
    @PostMapping("/logout")
    @Audited(action = "USER_LOGOUT", entity = "User")
    public ApiResponse<String> logout(@RequestBody(required = false) LogoutRequest request) {
        if (request != null) {
            authService.logout(request.getRefreshToken());
        }
        return ApiResponse.success("Logout successful", "Session ended");
    }

    /** Ends every session of the calling user, e.g. after a password change or lost device. */
    @PostMapping("/logout-all")
    @PreAuthorize("isAuthenticated()")
    @Audited(action = "USER_LOGOUT_ALL", entity = "User")
    public ApiResponse<String> logoutAll(Principal principal) {
        int revoked = authService.logoutAll(principal.getName());
        return ApiResponse.success("All sessions ended", revoked + " session token(s) revoked");
    }
}
