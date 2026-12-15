package com.digitallibrary.web;

import com.digitallibrary.BaseIntegrationTest;
import org.junit.jupiter.api.Test;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** PageSizeLimitInterceptor: list endpoints refuse a page size above app.pagination.max-page-size (100). */
class PageSizeLimitIntegrationTest extends BaseIntegrationTest {

    @Test
    void sizeAtTheLimit_isAccepted() throws Exception {
        createBook("Clean Code", "Technology", true);

        mockMvc.perform(get("/api/books").param("size", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content.length()").value(1));
    }

    @Test
    void sizeAboveTheLimit_isRejectedWith400() throws Exception {
        mockMvc.perform(get("/api/books").param("size", "101"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Page size must be between 1 and 100"));

        mockMvc.perform(get("/api/books/search").param("keyword", "x").param("size", "1000000"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void zeroOrNonNumericSize_isRejectedWith400() throws Exception {
        mockMvc.perform(get("/api/books").param("size", "0"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/books").param("size", "abc"))
                .andExpect(status().isBadRequest());
    }
}
