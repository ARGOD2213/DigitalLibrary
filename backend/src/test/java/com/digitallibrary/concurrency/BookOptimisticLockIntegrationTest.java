package com.digitallibrary.concurrency;

import com.digitallibrary.BaseIntegrationTest;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.Book;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Lost-update protection on PUT /api/books/{id} (real PostgreSQL via Testcontainers):
 * two edits based on the same version - the first wins, the second gets 409 instead of
 * silently overwriting the first one.
 */
class BookOptimisticLockIntegrationTest extends BaseIntegrationTest {

    @Autowired private ObjectMapper objectMapper;

    private AppUser vendor;
    private Book book;

    @BeforeEach
    void setUp() {
        vendor = createUser("vendor-lock@example.com", "ROLE_VENDOR");
        book = createOwnedBook("Original Title", vendor, new BigDecimal("199.00"));
    }

    private String updateJson(String title, Long version) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", title);
        body.put("author", "Some Author");
        body.put("category", "Technology");
        body.put("availableCopies", 10);
        body.put("price", 149.00);
        body.put("published", true);
        body.put("version", version);
        return objectMapper.writeValueAsString(body);
    }

    @Test
    void twoUpdatesWithTheSameVersion_secondOneGets409() throws Exception {
        String token = "Bearer " + tokenFor(vendor);
        Long versionBothClientsRead = bookRepository.findById(book.getId()).orElseThrow().getVersion();
        assertThat(versionBothClientsRead).isEqualTo(0L);

        // First editor saves: accepted, and the response carries the new version.
        mockMvc.perform(put("/api/books/" + book.getId())
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateJson("Edit from tab 1", versionBothClientsRead)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(1));

        // Second editor still holds version 0: rejected.
        mockMvc.perform(put("/api/books/" + book.getId())
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateJson("Edit from tab 2", versionBothClientsRead)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.message").value(
                        "This record was changed by someone else since you loaded it. Reload it and try again."));

        Book stored = bookRepository.findById(book.getId()).orElseThrow();
        assertThat(stored.getTitle()).isEqualTo("Edit from tab 1");
        assertThat(stored.getVersion()).isEqualTo(1L);
    }

    @Test
    void updateWithTheCurrentVersion_isAccepted() throws Exception {
        String token = "Bearer " + tokenFor(vendor);

        mockMvc.perform(put("/api/books/" + book.getId())
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateJson("First", 0L)))
                .andExpect(status().isOk());

        mockMvc.perform(put("/api/books/" + book.getId())
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateJson("Second, after reloading", 1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(2));
    }
}
