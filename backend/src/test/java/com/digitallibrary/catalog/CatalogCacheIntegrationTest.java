package com.digitallibrary.catalog;

import com.digitallibrary.BaseIntegrationTest;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.Book;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The public catalog page is cached in Redis and evicted by every write through the service.
 */
class CatalogCacheIntegrationTest extends BaseIntegrationTest {

    @Test
    void catalogPage_isServedFromRedis_untilAWriteEvictsIt() throws Exception {
        Book book = createBook("Original Title", "Technology", true);

        mockMvc.perform(get("/api/books")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].title").value("Original Title"));

        Set<String> keys = redisTemplate.keys("bookCatalog::*");
        assertThat(keys).isNotEmpty();

        // A change that bypasses the service (no eviction) is not visible: proves the cache is used.
        Book sneaky = bookRepository.findById(book.getId()).orElseThrow();
        sneaky.setTitle("Changed Behind The Cache");
        bookRepository.save(sneaky);
        mockMvc.perform(get("/api/books"))
                .andExpect(jsonPath("$.data.content[0].title").value("Original Title"));

        // A write through the API evicts the catalog cache, so readers see fresh data.
        AppUser admin = createUser("cache-admin@example.com", "ROLE_ADMIN");
        mockMvc.perform(put("/api/books/" + book.getId())
                        .header("Authorization", "Bearer " + tokenFor(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Updated Via API\",\"author\":\"A\",\"category\":\"Technology\",\"published\":true}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/books"))
                .andExpect(jsonPath("$.data.content[0].title").value("Updated Via API"));
    }

    @Test
    void unpublish_evictsCatalog_soBookDisappearsImmediately() throws Exception {
        Book book = createBook("Soon Hidden", "Technology", true);
        AppUser admin = createUser("cache-admin2@example.com", "ROLE_ADMIN");

        mockMvc.perform(get("/api/books")).andExpect(jsonPath("$.data.content.length()").value(1));
        mockMvc.perform(patch("/api/books/" + book.getId() + "/unpublish")
                        .header("Authorization", "Bearer " + tokenFor(admin)))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/books")).andExpect(jsonPath("$.data.content.length()").value(0));
    }

    @Test
    void cacheEntries_haveATtl() throws Exception {
        createBook("Any", "Technology", true);
        mockMvc.perform(get("/api/books")).andExpect(status().isOk());

        String key = redisTemplate.keys("bookCatalog::*").iterator().next();
        Long ttl = redisTemplate.getExpire(key);
        assertThat(ttl).isPositive().isLessThanOrEqualTo(300L);
    }
}
