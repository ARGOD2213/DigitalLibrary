package com.digitallibrary.vendor;

import com.digitallibrary.BaseIntegrationTest;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.enums.UserRole;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Reader applies, admin approves, the reader becomes a vendor and publishes. */
class VendorOnboardingIntegrationTest extends BaseIntegrationTest {

    @Autowired private ObjectMapper objectMapper;

    private long apply(String token) throws Exception {
        String body = mockMvc.perform(post("/api/vendors/apply")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"storeName\":\"Indie Press\",\"bio\":\"Small publisher\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body).path("data").path("id").asLong();
    }

    @Test
    void fullOnboarding_flow() throws Exception {
        AppUser reader = createUser("future-vendor@example.com", "ROLE_USER");
        AppUser admin = createUser("boss@example.com", "ROLE_ADMIN");
        String readerToken = tokenFor(reader);
        String adminToken = "Bearer " + tokenFor(admin);

        long profileId = apply(readerToken);

        // Not yet a vendor: cannot add books.
        mockMvc.perform(post("/api/books").header("Authorization", "Bearer " + readerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"T\",\"author\":\"A\",\"category\":\"C\"}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/vendors/pending").header("Authorization", adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content.length()").value(1));

        mockMvc.perform(put("/api/vendors/" + profileId + "/approve").header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"APPROVED\",\"commissionRate\":15.00}"))
                .andExpect(status().isOk());
        assertThat(appUserRepository.findById(reader.getId()).orElseThrow().getRole()).isEqualTo(UserRole.ROLE_VENDOR);

        // Same access token now works as a vendor: roles are read from the DB per request.
        mockMvc.perform(post("/api/books").header("Authorization", "Bearer " + readerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"First Release\",\"author\":\"A\",\"category\":\"C\",\"price\":99}"))
                .andExpect(status().isCreated());

        mockMvc.perform(get("/api/vendors/me/books").header("Authorization", "Bearer " + readerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].title").value("First Release"));

        assertThat(auditLogRepository.findAll())
                .extracting(a -> a.getAction() + ":" + a.getStatus())
                .contains("VENDOR_APPLY:SUCCESS", "VENDOR_APPROVE:SUCCESS");
    }

    @Test
    void applyingTwice_is409() throws Exception {
        AppUser reader = createUser("twice@example.com", "ROLE_USER");
        String token = tokenFor(reader);
        apply(token);
        mockMvc.perform(post("/api/vendors/apply")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"storeName\":\"Again\"}"))
                .andExpect(status().isConflict());
    }

    @Test
    void nonAdmin_cannotListOrApprove_403_notServerError() throws Exception {
        AppUser reader = createUser("nosy@example.com", "ROLE_USER");
        String token = "Bearer " + tokenFor(reader);
        long id = apply(tokenFor(reader));

        mockMvc.perform(get("/api/vendors/pending").header("Authorization", token))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/vendors/" + id + "/approve").header("Authorization", token))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/vendors/pending"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void commissionRateOutsideZeroToHundred_isRejected() throws Exception {
        AppUser reader = createUser("greedy@example.com", "ROLE_USER");
        AppUser admin = createUser("admin2@example.com", "ROLE_ADMIN");
        long id = apply(tokenFor(reader));

        mockMvc.perform(put("/api/vendors/" + id + "/approve").header("Authorization", "Bearer " + tokenFor(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"APPROVED\",\"commissionRate\":150}"))
                .andExpect(status().isBadRequest());
        assertThat(appUserRepository.findById(reader.getId()).orElseThrow().getRole()).isEqualTo(UserRole.ROLE_USER);
    }
}
