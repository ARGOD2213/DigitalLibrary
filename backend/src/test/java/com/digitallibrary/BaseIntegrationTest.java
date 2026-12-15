package com.digitallibrary;

import com.digitallibrary.entity.*;
import com.digitallibrary.repository.*;
import com.digitallibrary.security.*;
import com.digitallibrary.dto.*;
import com.digitallibrary.enums.*;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import java.util.List;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Base integration test class. Starts the full Spring context against real
 * PostgreSQL (schema built by Flyway) and Redis containers, and provides helpers
 * for seeding users, books and generating JWT tokens.
 *
 * <p>The containers are started once per JVM (singleton pattern) so every test
 * class shares them and Spring's context cache keeps working.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
public abstract class BaseIntegrationTest {

    public static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    @SuppressWarnings("resource")
    protected static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    static {
        POSTGRES.start();
        REDIS.start();
    }

    @DynamicPropertySource
    static void containerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @Autowired protected MockMvc mockMvc;
    @Autowired protected AppUserRepository appUserRepository;
    @Autowired protected BookRepository bookRepository;
    @Autowired protected ReviewRepository reviewRepository;
    @Autowired protected FavoriteRepository favoriteRepository;
    @Autowired protected ReadingHistoryRepository readingHistoryRepository;
    @Autowired protected RefreshTokenRepository refreshTokenRepository;
    @Autowired protected AuditLogRepository auditLogRepository;
    @Autowired protected PaymentRepository paymentRepository;
    @Autowired protected PasswordEncoder passwordEncoder;
    @Autowired protected JwtService jwtService;

    @Autowired protected JdbcTemplate jdbcTemplate;
    @Autowired protected StringRedisTemplate redisTemplate;

    /** Every test starts from empty tables and an empty Redis (cache entries, rate-limit counters). */
    @BeforeEach
    void resetState() {
        List<String> tables = jdbcTemplate.queryForList(
                "SELECT tablename FROM pg_tables WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history'",
                String.class);
        jdbcTemplate.execute("TRUNCATE TABLE " + String.join(", ", tables) + " RESTART IDENTITY CASCADE");
        try {
            redisTemplate.execute((RedisCallback<Object>) connection -> {
                connection.serverCommands().flushAll();
                return null;
            });
        } catch (RuntimeException ignored) {
            // Redis-outage tests deliberately point at an unreachable Redis.
        }
    }

    protected AppUser createUser(String email, String roleStr) {
        AppUser user = new AppUser();
        user.setUsername(email.split("@")[0] + "_" + System.nanoTime());
        user.setEmail(email);
        user.setPassword(passwordEncoder.encode("Test@1234"));
        user.setFullName("Test User");
        user.setRole(com.digitallibrary.enums.UserRole.valueOf(roleStr));
        user.setPhoneNumber("9999999999");
        user.setStatus("ACTIVE");
        return appUserRepository.save(user);
    }

    protected String tokenFor(AppUser user) {
        org.springframework.security.core.userdetails.User ud =
                new org.springframework.security.core.userdetails.User(
                        user.getEmail(), user.getPassword(),
                        java.util.Collections.singletonList(
                                new org.springframework.security.core.authority.SimpleGrantedAuthority(user.getRole().name())
                        )
                );
        return jwtService.generateToken(ud);
    }

    protected Book createBook(String title, String category, boolean published) {
        Book book = new Book(title, "Test Author", category, null, 200);
        book.setDescription("Test description");
        book.setPublished(published);
        book.setStatus(published ? "PUBLISHED" : "DRAFT");
        book.setFree(true);
        return bookRepository.save(book);
    }

    protected Book createOwnedBook(String title, AppUser owner, java.math.BigDecimal price) {
        Book book = new Book(title, "Test Author", "Technology", null, 100);
        book.setPublished(true);
        book.setStatus("PUBLISHED");
        book.setFree(price.signum() == 0);
        book.setPrice(price);
        book.setUploadedByUserId(owner.getId());
        return bookRepository.save(book);
    }
}
