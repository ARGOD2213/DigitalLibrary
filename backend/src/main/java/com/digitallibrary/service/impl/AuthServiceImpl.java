package com.digitallibrary.service.impl;

import com.digitallibrary.dto.AuthResponse;
import com.digitallibrary.dto.LoginRequest;
import com.digitallibrary.dto.RegisterRequest;
import com.digitallibrary.dto.TokenRefreshResponse;
import com.digitallibrary.dto.UserResponse;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.enums.SubscriptionPlan;
import com.digitallibrary.enums.UserRole;
import com.digitallibrary.exception.AuthenticationException;
import com.digitallibrary.repository.AppUserRepository;
import com.digitallibrary.security.AccessTokenDenylist;
import com.digitallibrary.security.CustomUserDetailsService;
import com.digitallibrary.security.JwtService;
import com.digitallibrary.service.AuthService;
import com.digitallibrary.service.RefreshTokenService;
import com.digitallibrary.service.RefreshTokenService.IssuedRefreshToken;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

@Service
public class AuthServiceImpl implements AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthServiceImpl.class);

    private final AuthenticationManager authenticationManager;
    private final JwtService jwtService;
    private final CustomUserDetailsService userDetailsService;
    private final AppUserRepository appUserRepository;
    private final RefreshTokenService refreshTokenService;
    private final PasswordEncoder passwordEncoder;
    private final AccessTokenDenylist accessTokenDenylist;

    public AuthServiceImpl(AuthenticationManager authenticationManager,
                           JwtService jwtService,
                           CustomUserDetailsService userDetailsService,
                           AppUserRepository appUserRepository,
                           RefreshTokenService refreshTokenService,
                           PasswordEncoder passwordEncoder,
                           AccessTokenDenylist accessTokenDenylist) {
        this.authenticationManager = authenticationManager;
        this.jwtService = jwtService;
        this.userDetailsService = userDetailsService;
        this.appUserRepository = appUserRepository;
        this.refreshTokenService = refreshTokenService;
        this.passwordEncoder = passwordEncoder;
        this.accessTokenDenylist = accessTokenDenylist;
    }

    /**
     * The two "already exists" checks give a friendly 400 message. They are not
     * race-proof on their own: if two requests with the same email arrive together,
     * both can pass the check. The UNIQUE constraints on users.email and
     * users.username then reject the second insert, which GlobalExceptionHandler
     * turns into 409 Conflict. So duplicates are impossible either way.
     */
    @Override
    @Transactional
    public UserResponse register(RegisterRequest request) {
        if (appUserRepository.findByEmail(request.getEmail()).isPresent()) {
            throw new IllegalArgumentException("Email is already registered");
        }
        if (appUserRepository.existsByUsername(request.getUsername())) {
            throw new IllegalArgumentException("Username is already taken");
        }

        AppUser newUser = new AppUser(
                request.getUsername(),
                request.getEmail(),
                passwordEncoder.encode(request.getPassword()),   // BCrypt hash, never the plain password
                request.getFullName(),
                UserRole.ROLE_USER                                 // self-registration can never pick a role
        );
        newUser.setPhoneNumber(request.getPhoneNumber());
        newUser.setSubscriptionPlan(SubscriptionPlan.FREE);
        newUser.setEmailVerified(true); // Default verified for demo/dev

        AppUser savedUser = appUserRepository.save(newUser);
        return UserResponse.fromEntity(savedUser);
    }

    /**
     * AuthenticationManager checks the BCrypt password and the account status.
     * Wrong password -> BadCredentialsException, disabled account -> DisabledException;
     * GlobalExceptionHandler maps both to 401.
     */
    @Override
    public AuthResponse login(LoginRequest request) {
        Authentication authentication = authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(request.getEmail(), request.getPassword()));

        UserDetails userDetails = (UserDetails) authentication.getPrincipal();
        String accessToken = jwtService.generateToken(userDetails);
        AppUser appUser = appUserRepository.findByEmail(userDetails.getUsername()).orElseThrow();

        IssuedRefreshToken refreshToken = refreshTokenService.createRefreshToken(appUser);
        return new AuthResponse(accessToken, refreshToken.rawToken(), UserResponse.fromEntity(appUser));
    }

    /**
     * Deliberately NOT @Transactional. rotateRefreshToken() commits its own work
     * (including "revoke the whole family" on reuse) even when it throws 401. If this
     * method opened an outer transaction, that exception would roll the revocation
     * back and a stolen token family would stay alive.
     */
    @Override
    public TokenRefreshResponse refresh(String refreshToken) {
        IssuedRefreshToken rotated = refreshTokenService.rotateRefreshToken(refreshToken);
        AppUser user = rotated.user();

        // An admin may have disabled the account since the last login: kill all its sessions.
        if (!user.isActive()) {
            refreshTokenService.revokeUserTokens(user.getId());
            throw new AuthenticationException("Account is disabled.");
        }

        UserDetails userDetails = userDetailsService.loadUserByUsername(user.getEmail());
        String newAccessToken = jwtService.generateToken(userDetails);
        return new TokenRefreshResponse(newAccessToken, rotated.rawToken());
    }

    @Override
    public void logout(String refreshToken, String accessToken) {
        if (refreshToken != null) {
            refreshTokenService.logout(refreshToken);
        }
        denyAccessToken(accessToken);
    }

    @Override
    public int logoutAll(String userEmail, String accessToken) {
        AppUser user = appUserRepository.findByEmail(userEmail)
                .orElseThrow(() -> new AuthenticationException("Unknown user"));
        int revoked = refreshTokenService.revokeUserTokens(user.getId());
        // Kill the access tokens too: the caller's by its jti, every other device's by
        // "issued before now" (they are still valid for up to 15 minutes otherwise).
        denyAccessToken(accessToken);
        accessTokenDenylist.denyAllIssuedBefore(user.getEmail(), Instant.now(), jwtService.accessTokenLifetime());
        return revoked;
    }

    /**
     * Puts the access token's id on the Redis deny-list until the token would expire, so
     * it stops working now instead of in up to 15 minutes. Only a correctly signed,
     * unexpired token is accepted here; anything else is ignored (logout stays a 200).
     */
    private void denyAccessToken(String accessToken) {
        if (accessToken == null || accessToken.isBlank()) {
            return;
        }
        try {
            accessTokenDenylist.deny(jwtService.extractTokenId(accessToken),
                    jwtService.remainingLifetime(accessToken));
        } catch (RuntimeException e) {
            log.debug("Logout ignored an invalid or expired access token: {}", e.getMessage());
        }
    }
}
