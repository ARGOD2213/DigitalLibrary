package com.digitallibrary.resilience;

import com.digitallibrary.BaseIntegrationTest;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.Book;
import com.digitallibrary.enums.UserRole;
import com.digitallibrary.repository.AppUserRepository;
import com.digitallibrary.repository.BookRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Starts the application with Redis pointing at a closed port (real PostgreSQL from
 * the shared container): the API must keep working with the cache bypassed and
 * in-memory rate limiting, and report itself degraded rather than down.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RedisOutageIntegrationTest {

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", BaseIntegrationTest.POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", BaseIntegrationTest.POSTGRES::getUsername);
        registry.add("spring.datasource.password", BaseIntegrationTest.POSTGRES::getPassword);
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", () -> 1);
        registry.add("spring.data.redis.timeout", () -> "200ms");
        registry.add("spring.data.redis.connect-timeout", () -> "200ms");
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private BookRepository bookRepository;
    @Autowired private AppUserRepository appUserRepository;
    @Autowired private PasswordEncoder passwordEncoder;

    @BeforeEach
    void clean() {
        jdbcTemplate.execute("TRUNCATE TABLE books, refresh_tokens, audit_logs, users RESTART IDENTITY CASCADE");
    }

    @Test
    void catalogStillServed_fromDatabase_whenRedisIsDown() throws Exception {
        Book book = new Book("Served Without Cache", "Author", "Technology", null, 10);
        book.setPublished(true);
        bookRepository.save(book);

        mockMvc.perform(get("/api/books"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].title").value("Served Without Cache"));
    }

    @Test
    void loginStillWorks_whenRedisIsDown() throws Exception {
        AppUser user = new AppUser("outage", "outage@example.com", passwordEncoder.encode("Test@1234"),
                "Outage User", UserRole.ROLE_USER);
        user.setStatus("ACTIVE");
        appUserRepository.save(user);

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"outage@example.com\",\"password\":\"Test@1234\"}"))
                .andExpect(status().isOk());
    }

    /** The access-token deny-list fails open by default: signed-in calls keep working. */
    @Test
    void signedInCallsStillWork_whenRedisIsDown() throws Exception {
        AppUser user = new AppUser("outage2", "outage2@example.com", passwordEncoder.encode("Test@1234"),
                "Outage User", UserRole.ROLE_USER);
        user.setStatus("ACTIVE");
        appUserRepository.save(user);

        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"outage2@example.com\",\"password\":\"Test@1234\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        int start = body.indexOf("\"token\":\"") + "\"token\":\"".length();
        String accessToken = body.substring(start, body.indexOf('"', start));

        mockMvc.perform(get("/api/payments/me").header("Authorization", "Bearer " + accessToken))
                .andExpect(status().isOk());
    }

    @Test
    void health_reportsDegraded_butStaysUp() throws Exception {
        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.database").value("UP"))
                .andExpect(jsonPath("$.data.redis").value("DOWN"));
    }
}
