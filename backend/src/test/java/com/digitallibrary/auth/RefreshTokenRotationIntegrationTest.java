package com.digitallibrary.auth;

import com.digitallibrary.BaseIntegrationTest;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.RefreshToken;
import com.digitallibrary.exception.AuthenticationException;
import com.digitallibrary.service.RefreshTokenService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Refresh-token rotation, reuse detection and revocation against real PostgreSQL.
 */
class RefreshTokenRotationIntegrationTest extends BaseIntegrationTest {

    @Autowired private ObjectMapper objectMapper;
    @Autowired private RefreshTokenService refreshTokenService;

    private record Tokens(String access, String refresh) {}

    private Tokens login(String email) throws Exception {
        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("email", email, "password", "Test@1234"))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode data = objectMapper.readTree(body).path("data");
        return new Tokens(data.path("token").asText(), data.path("refreshToken").asText());
    }

    private ResultActions refresh(String refreshToken) throws Exception {
        return mockMvc.perform(post("/api/auth/refresh")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("refreshToken", refreshToken))));
    }

    private Tokens refreshOk(String refreshToken) throws Exception {
        String body = refresh(refreshToken).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode data = objectMapper.readTree(body).path("data");
        return new Tokens(data.path("accessToken").asText(), data.path("refreshToken").asText());
    }

    @Test
    void refresh_rotatesToken_andNewAccessTokenWorks() throws Exception {
        createUser("rotate@example.com", "ROLE_USER");
        Tokens first = login("rotate@example.com");

        Tokens second = refreshOk(first.refresh());

        assertThat(second.refresh()).isNotBlank().isNotEqualTo(first.refresh());
        mockMvc.perform(get("/api/payments/me").header("Authorization", "Bearer " + second.access()))
                .andExpect(status().isOk());
        // The new token can itself be rotated again.
        refreshOk(second.refresh());
    }

    @Test
    void replayingRotatedToken_revokesWholeFamily_includingTheLatestToken() throws Exception {
        createUser("victim@example.com", "ROLE_USER");
        Tokens original = login("victim@example.com");
        Tokens legit = refreshOk(original.refresh());   // legitimate client rotates

        // Attacker replays the stolen, already-rotated token.
        refresh(original.refresh())
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Refresh token reuse detected. Please log in again."));

        // The revocation must have been committed (not rolled back with the 401):
        // the legitimate client's newest token is now dead too.
        refresh(legit.refresh()).andExpect(status().isUnauthorized());
        List<RefreshToken> family = refreshTokenRepository.findAll();
        assertThat(family).allMatch(RefreshToken::isRevoked);
        assertThat(family).anyMatch(t -> t.getRevokedReason() == RefreshToken.RevokedReason.REUSE_DETECTED);
    }

    @Test
    void reuseInOneFamily_doesNotLogOutOtherDevices() throws Exception {
        createUser("multi@example.com", "ROLE_USER");
        Tokens laptop = login("multi@example.com");
        Tokens phone = login("multi@example.com");

        refreshOk(laptop.refresh());
        refresh(laptop.refresh()).andExpect(status().isUnauthorized()); // replay on laptop family

        refreshOk(phone.refresh()); // phone session unaffected
    }

    @Test
    void logout_revokesFamily_andIsIdempotent() throws Exception {
        createUser("logout@example.com", "ROLE_USER");
        Tokens tokens = login("logout@example.com");
        Tokens rotated = refreshOk(tokens.refresh());

        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/api/auth/logout")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("refreshToken", rotated.refresh()))))
                    .andExpect(status().isOk());
        }

        refresh(rotated.refresh())
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Refresh token was revoked. Please log in again."));
    }

    @Test
    void logout_withUnknownToken_stillReturns200() throws Exception {
        mockMvc.perform(post("/api/auth/logout")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshToken\":\"does-not-exist\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void logoutAll_revokesEverySession() throws Exception {
        createUser("all@example.com", "ROLE_USER");
        Tokens a = login("all@example.com");
        Tokens b = login("all@example.com");

        mockMvc.perform(post("/api/auth/logout-all").header("Authorization", "Bearer " + a.access()))
                .andExpect(status().isOk());

        refresh(a.refresh()).andExpect(status().isUnauthorized());
        refresh(b.refresh()).andExpect(status().isUnauthorized());
    }

    @Test
    void logoutAll_withoutAccessToken_is401() throws Exception {
        mockMvc.perform(post("/api/auth/logout-all")).andExpect(status().isUnauthorized());
    }

    @Test
    void unknownOrMissingRefreshToken_is401() throws Exception {
        refresh("not-a-real-token").andExpect(status().isUnauthorized());
    }

    @Test
    void refreshTokens_areStoredHashed() throws Exception {
        createUser("hash@example.com", "ROLE_USER");
        Tokens tokens = login("hash@example.com");

        RefreshToken stored = refreshTokenRepository.findAll().get(0);
        assertThat(stored.getToken()).isNotEqualTo(tokens.refresh()).hasSize(64).matches("[0-9a-f]+");
        assertThat(stored.getFamilyId()).isNotBlank();
    }

    @Test
    void concurrentRefreshWithSameToken_onlyOneWins() throws Exception {
        AppUser user = createUser("race@example.com", "ROLE_USER");
        String raw = refreshTokenService.createRefreshToken(user).rawToken();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        Callable<Boolean> attempt = () -> {
            start.await();
            try {
                refreshTokenService.rotateRefreshToken(raw);
                return true;
            } catch (AuthenticationException e) {
                return false;
            }
        };
        results.add(pool.submit(attempt));
        results.add(pool.submit(attempt));
        start.countDown();

        int successes = 0;
        for (Future<Boolean> f : results) {
            if (f.get()) successes++;
        }
        pool.shutdown();

        // Row lock serialises the two refreshes: exactly one rotation succeeds; the loser
        // is seen as a replay of a rotated token.
        assertThat(successes).isEqualTo(1);
    }
}
