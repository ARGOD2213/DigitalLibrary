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
import com.digitallibrary.security.CustomUserDetailsService;
import com.digitallibrary.security.JwtService;
import com.digitallibrary.service.AuthService;
import com.digitallibrary.service.RefreshTokenService;
import com.digitallibrary.service.RefreshTokenService.IssuedRefreshToken;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthServiceImpl implements AuthService {

    private final AuthenticationManager authenticationManager;
    private final JwtService jwtService;
    private final CustomUserDetailsService userDetailsService;
    private final AppUserRepository appUserRepository;
    private final RefreshTokenService refreshTokenService;
    private final PasswordEncoder passwordEncoder;

    public AuthServiceImpl(AuthenticationManager authenticationManager,
                           JwtService jwtService,
                           CustomUserDetailsService userDetailsService,
                           AppUserRepository appUserRepository,
                           RefreshTokenService refreshTokenService,
                           PasswordEncoder passwordEncoder) {
        this.authenticationManager = authenticationManager;
        this.jwtService = jwtService;
        this.userDetailsService = userDetailsService;
        this.appUserRepository = appUserRepository;
        this.refreshTokenService = refreshTokenService;
        this.passwordEncoder = passwordEncoder;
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
    public void logout(String refreshToken) {
        if (refreshToken != null) {
            refreshTokenService.logout(refreshToken);
        }
    }

    @Override
    public int logoutAll(String userEmail) {
        AppUser user = appUserRepository.findByEmail(userEmail)
                .orElseThrow(() -> new AuthenticationException("Unknown user"));
        return refreshTokenService.revokeUserTokens(user.getId());
    }
}
