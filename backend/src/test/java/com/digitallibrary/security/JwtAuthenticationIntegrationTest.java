package com.digitallibrary.security;

import com.digitallibrary.BaseIntegrationTest;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.AuditLog;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.nio.charset.StandardCharsets;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Every way an access token can be wrong must end in 401, never 403 or 500. */
class JwtAuthenticationIntegrationTest extends BaseIntegrationTest {

    private static final String SECRET = "test-secret-key-that-is-long-enough-for-hmac-sha256-algorithm";

    private static String token(String subject, Date expiresAt, String secret) {
        return Jwts.builder()
                .subject(subject)
                .issuedAt(new Date(expiresAt.getTime() - 60_000))
                .expiration(expiresAt)
                .signWith(Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8)))
                .compact();
    }

    @Test
    void validToken_isAccepted() throws Exception {
        AppUser user = createUser("ok@example.com", "ROLE_USER");
        mockMvc.perform(get("/api/payments/me").header("Authorization", "Bearer " + tokenFor(user)))
                .andExpect(status().isOk());
    }

    @Test
    void expiredToken_is401() throws Exception {
        createUser("expired@example.com", "ROLE_USER");
        String expired = token("expired@example.com", new Date(System.currentTimeMillis() - 1000), SECRET);
        mockMvc.perform(get("/api/payments/me").header("Authorization", "Bearer " + expired))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    void tokenSignedWithAnotherKey_is401() throws Exception {
        createUser("forged@example.com", "ROLE_ADMIN");
        String forged = token("forged@example.com", new Date(System.currentTimeMillis() + 600_000),
                "attacker-controlled-secret-that-is-also-long-enough-123456");
        mockMvc.perform(get("/api/admin/audit-logs").header("Authorization", "Bearer " + forged))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void garbageOrMalformedHeader_is401() throws Exception {
        mockMvc.perform(get("/api/payments/me").header("Authorization", "Bearer not.a.jwt"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/payments/me").header("Authorization", "Basic dXNlcjpwYXNz"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void tokenOfDisabledAccount_is401_evenBeforeExpiry() throws Exception {
        AppUser user = createUser("disabled@example.com", "ROLE_USER");
        String token = tokenFor(user);
        user.setActive(false);
        appUserRepository.save(user);

        mockMvc.perform(get("/api/payments/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void tokenOfDeletedAccount_is401() throws Exception {
        AppUser user = createUser("gone@example.com", "ROLE_USER");
        String token = tokenFor(user);
        appUserRepository.delete(user);

        mockMvc.perform(get("/api/payments/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void roleIsReadFromDatabase_soDemotionTakesEffectImmediately() throws Exception {
        AppUser admin = createUser("demoted@example.com", "ROLE_ADMIN");
        String token = tokenFor(admin);
        mockMvc.perform(get("/api/admin/audit-logs").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        admin.setRole(com.digitallibrary.enums.UserRole.ROLE_USER);
        appUserRepository.save(admin);

        mockMvc.perform(get("/api/admin/audit-logs").header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden());
    }

    @Test
    void disabledAccount_cannotLogIn() throws Exception {
        AppUser user = createUser("blocked@example.com", "ROLE_USER");
        user.setActive(false);
        appUserRepository.save(user);

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"blocked@example.com\",\"password\":\"Test@1234\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void loginAttempts_areAudited_withClaimedEmail() throws Exception {
        createUser("audited@example.com", "ROLE_USER");

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"audited@example.com\",\"password\":\"wrong\"}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"audited@example.com\",\"password\":\"Test@1234\"}"))
                .andExpect(status().isOk());

        assertThat(auditLogRepository.findAll())
                .filteredOn(a -> "USER_LOGIN".equals(a.getAction()))
                .extracting(AuditLog::getStatus, AuditLog::getUsername)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("FAILURE", "audited@example.com"),
                        org.assertj.core.groups.Tuple.tuple("SUCCESS", "audited@example.com"));
    }
}
