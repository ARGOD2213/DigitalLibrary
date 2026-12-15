package com.digitallibrary.catalog;

import com.digitallibrary.BaseIntegrationTest;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.AuditLog;
import com.digitallibrary.entity.Book;
import com.digitallibrary.entity.VendorProfile;
import com.digitallibrary.repository.VendorProfileRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Role (URL) rules plus object-level ownership: a vendor may only change their own books.
 */
class BookOwnershipIntegrationTest extends BaseIntegrationTest {

    @Autowired private ObjectMapper objectMapper;
    @Autowired private VendorProfileRepository vendorProfileRepository;

    private AppUser vendorA;
    private AppUser vendorB;
    private Book bookOfA;

    @BeforeEach
    void setUp() {
        vendorA = createUser("vendor-a@example.com", "ROLE_VENDOR");
        vendorB = createUser("vendor-b@example.com", "ROLE_VENDOR");
        bookOfA = createOwnedBook("Vendor A's Book", vendorA, new BigDecimal("199.00"));
    }

    private String bookJson(String title) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", title);
        body.put("author", "Some Author");
        body.put("category", "Technology");
        body.put("availableCopies", 10);
        body.put("price", 149.00);
        body.put("published", true);
        return objectMapper.writeValueAsString(body);
    }

    @Test
    void owner_canUpdateOwnBook() throws Exception {
        mockMvc.perform(put("/api/books/" + bookOfA.getId())
                        .header("Authorization", "Bearer " + tokenFor(vendorA))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bookJson("Renamed by owner")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.title").value("Renamed by owner"));
    }

    @Test
    void otherVendor_cannotUpdate_publishOrUnpublish_isForbidden() throws Exception {
        String tokenB = "Bearer " + tokenFor(vendorB);

        mockMvc.perform(put("/api/books/" + bookOfA.getId())
                        .header("Authorization", tokenB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bookJson("Hijacked")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("You can only modify books you own"));
        mockMvc.perform(patch("/api/books/" + bookOfA.getId() + "/unpublish").header("Authorization", tokenB))
                .andExpect(status().isForbidden());
        mockMvc.perform(patch("/api/books/" + bookOfA.getId() + "/publish").header("Authorization", tokenB))
                .andExpect(status().isForbidden());

        Book reloaded = bookRepository.findById(bookOfA.getId()).orElseThrow();
        assertThat(reloaded.getTitle()).isEqualTo("Vendor A's Book");
        assertThat(reloaded.isPublished()).isTrue();
    }

    @Test
    void forbiddenAttempt_isAuditedAsFailure() throws Exception {
        mockMvc.perform(put("/api/books/" + bookOfA.getId())
                        .header("Authorization", "Bearer " + tokenFor(vendorB))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bookJson("Hijacked")))
                .andExpect(status().isForbidden());

        AuditLog log = auditLogRepository.findAll().stream()
                .filter(a -> "BOOK_UPDATE".equals(a.getAction())).findFirst().orElseThrow();
        assertThat(log.getStatus()).isEqualTo("FAILURE");
        assertThat(log.getUsername()).isEqualTo("vendor-b@example.com");
        assertThat(log.getEntityId()).isEqualTo(String.valueOf(bookOfA.getId()));
    }

    @Test
    void admin_canUpdateAnyBook() throws Exception {
        AppUser admin = createUser("admin@example.com", "ROLE_ADMIN");
        mockMvc.perform(put("/api/books/" + bookOfA.getId())
                        .header("Authorization", "Bearer " + tokenFor(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bookJson("Moderated title")))
                .andExpect(status().isOk());
    }

    @Test
    void reader_gets403_andAnonymous_gets401() throws Exception {
        AppUser reader = createUser("reader@example.com", "ROLE_USER");
        mockMvc.perform(put("/api/books/" + bookOfA.getId())
                        .header("Authorization", "Bearer " + tokenFor(reader))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bookJson("x")))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/books/" + bookOfA.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bookJson("x")))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void vendor_cannotDeleteEvenOwnBook_onlyAdminDeletes() throws Exception {
        mockMvc.perform(delete("/api/books/" + bookOfA.getId()).header("Authorization", "Bearer " + tokenFor(vendorA)))
                .andExpect(status().isForbidden());
    }

    @Test
    void draft_isHiddenFromPublicAndOtherVendors_butVisibleToOwnerAndAdmin() throws Exception {
        Book draft = createOwnedBook("Secret Draft", vendorA, new BigDecimal("10.00"));
        draft.setPublished(false);
        draft.setStatus("DRAFT");
        bookRepository.save(draft);
        String url = "/api/books/" + draft.getId();

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url))
                .andExpect(status().isNotFound());
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url)
                        .header("Authorization", "Bearer " + tokenFor(vendorB)))
                .andExpect(status().isNotFound());
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url)
                        .header("Authorization", "Bearer " + tokenFor(vendorA)))
                .andExpect(status().isOk());
        AppUser admin = createUser("draft-admin@example.com", "ROLE_ADMIN");
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url)
                        .header("Authorization", "Bearer " + tokenFor(admin)))
                .andExpect(status().isOk());
    }

    @Test
    void updatingMissingBook_is404() throws Exception {
        mockMvc.perform(put("/api/books/999999")
                        .header("Authorization", "Bearer " + tokenFor(vendorA))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bookJson("x")))
                .andExpect(status().isNotFound());
    }

    @Test
    void vendorCreatedBook_isOwnedByThatVendor_andLinkedToVendorProfile() throws Exception {
        VendorProfile profile = vendorProfileRepository.save(new VendorProfile(vendorB, "B Books", "bio"));

        String body = mockMvc.perform(post("/api/books")
                        .header("Authorization", "Bearer " + tokenFor(vendorB))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bookJson("Created by B")))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        long id = objectMapper.readTree(body).path("data").path("id").asLong();

        Book created = bookRepository.findById(id).orElseThrow();
        assertThat(created.getUploadedByUserId()).isEqualTo(vendorB.getId());
        assertThat(vendorProfileRepository.findById(profile.getId())).isPresent();

        // ...and vendor A cannot touch it.
        mockMvc.perform(patch("/api/books/" + id + "/unpublish").header("Authorization", "Bearer " + tokenFor(vendorA)))
                .andExpect(status().isForbidden());
    }
}
