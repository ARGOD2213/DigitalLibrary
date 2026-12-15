package com.digitallibrary.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private final JwtService jwtService;
    private final CustomUserDetailsService userDetailsService;
    private final AccessTokenDenylist accessTokenDenylist;

    public JwtAuthenticationFilter(JwtService jwtService, CustomUserDetailsService userDetailsService,
                                   AccessTokenDenylist accessTokenDenylist) {
        this.jwtService = jwtService;
        this.userDetailsService = userDetailsService;
        this.accessTokenDenylist = accessTokenDenylist;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String authHeader = request.getHeader("Authorization");

        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            filterChain.doFilter(request, response);
            return;
        }

        try {
            String token = authHeader.substring("Bearer ".length());
            String email = jwtService.extractEmail(token);

            // A logged-out token is treated like an invalid one: the request continues
            // anonymous and protected endpoints answer 401.
            if (accessTokenDenylist.isDenied(jwtService.extractTokenId(token), email,
                    jwtService.extractIssuedAt(token))) {
                logger.debug("Rejected JWT: token was logged out");
                filterChain.doFilter(request, response);
                return;
            }

            if (email != null && SecurityContextHolder.getContext().getAuthentication() == null) {
                UserDetails userDetails = userDetailsService.loadUserByUsername(email);
                // Roles and account status come from the DB on every request, so a role
                // change or a disabled account takes effect without waiting for expiry.
                if (userDetails.isEnabled() && jwtService.isTokenValid(token, userDetails)) {
                    UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                            userDetails,
                            null,
                            userDetails.getAuthorities()
                    );
                    authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                    SecurityContextHolder.getContext().setAuthentication(authentication);
                }
            }
        } catch (Exception e) {
            // Invalid/expired/tampered token: continue unauthenticated, so protected
            // endpoints answer 401 via the entry point.
            logger.debug("Rejected JWT: " + e.getMessage());
        }

        filterChain.doFilter(request, response);
    }
}
