package com.digitallibrary.security;

import com.digitallibrary.BaseIntegrationTest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Access-token revocation with a real Redis (Testcontainers): after logout or logout-all,
 * the access token used for that call is rejected with 401 even though it has not expired.
 */
class AccessTokenDenylistIntegrationTest extends BaseIntegrationTest {

    @Autowired
    private ObjectMapper objectMapper;

    private record Tokens(String access, String refresh) {}

    @Test
    void issuedTokens_carryAUniqueId() throws Exception {
        createUser("jti@example.com", "ROLE_USER");

        String first = login("jti@example.com").access();
        String second = login("jti@example.com").access();

        assertThat(jwtService.extractTokenId(first)).isNotBlank();
        assertThat(jwtService.extractTokenId(first)).isNotEqualTo(jwtService.extractTokenId(second));
    }

    @Test
    void logout_revokesTheAccessTokenAtOnce() throws Exception {
        createUser("deny@example.com", "ROLE_USER");
        Tokens tokens = login("deny@example.com");
        callProtected(tokens.access()).andExpect(status().isOk());

        mockMvc.perform(post("/api/auth/logout")
                        .header("Authorization", "Bearer " + tokens.access())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("refreshToken", tokens.refresh()))))
                .andExpect(status().isOk());

        callProtected(tokens.access()).andExpect(status().isUnauthorized());

        // The key lives exactly as long as the token would have: TTL > 0 and <= 1 hour (test lifetime).
        String key = "jwt:denylist:" + jwtService.extractTokenId(tokens.access());
        Long ttlSeconds = redisTemplate.getExpire(key);
        assertThat(ttlSeconds).isPositive().isLessThanOrEqualTo(3600L);
    }

    @Test
    void logout_doesNotAffectTheUsersOtherDevices() throws Exception {
        createUser("two-devices@example.com", "ROLE_USER");
        Tokens phone = login("two-devices@example.com");
        Tokens laptop = login("two-devices@example.com");

        mockMvc.perform(post("/api/auth/logout").header("Authorization", "Bearer " + phone.access()))
                .andExpect(status().isOk());

        callProtected(phone.access()).andExpect(status().isUnauthorized());
        callProtected(laptop.access()).andExpect(status().isOk());
    }

    @Test
    void logoutAll_revokesTheAccessTokensOfEveryDevice_butANewLoginWorks() throws Exception {
        createUser("deny-all@example.com", "ROLE_USER");
        Tokens phone = login("deny-all@example.com");
        Tokens laptop = login("deny-all@example.com");
        // JWT "iat" has whole-second precision: make sure the logout-all below happens in a
        // later second than the phone's login, as it would in real life.
        Thread.sleep(1100);

        mockMvc.perform(post("/api/auth/logout-all").header("Authorization", "Bearer " + laptop.access()))
                .andExpect(status().isOk());

        callProtected(laptop.access()).andExpect(status().isUnauthorized());   // caller: by its jti
        callProtected(phone.access()).andExpect(status().isUnauthorized());    // other device: issued before

        Tokens afterwards = login("deny-all@example.com");
        callProtected(afterwards.access()).andExpect(status().isOk());

        Long cutoffTtl = redisTemplate.getExpire("jwt:revoked-before:deny-all@example.com");
        assertThat(cutoffTtl).isPositive().isLessThanOrEqualTo(3600L);
    }

    @Test
    void logoutWithAForgedToken_isStill200_andStoresNothing() throws Exception {
        mockMvc.perform(post("/api/auth/logout").header("Authorization", "Bearer not.a.jwt"))
                .andExpect(status().isOk());

        Set<String> keys = redisTemplate.keys("jwt:denylist:*");
        assertThat(keys).isEmpty();
    }

    private Tokens login(String email) throws Exception {
        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("email", email, "password", "Test@1234"))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode data = objectMapper.readTree(body).path("data");
        return new Tokens(data.path("token").asText(), data.path("refreshToken").asText());
    }

    private org.springframework.test.web.servlet.ResultActions callProtected(String accessToken) throws Exception {
        return mockMvc.perform(get("/api/payments/me").header("Authorization", "Bearer " + accessToken));
    }
}
