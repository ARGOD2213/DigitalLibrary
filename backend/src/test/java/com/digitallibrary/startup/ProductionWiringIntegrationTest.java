package com.digitallibrary.startup;

import com.digitallibrary.service.AiService;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.google.genai.GoogleGenAiChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.ses.SesClient;
import software.amazon.awssdk.services.sns.SnsClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Starts the app with the real production settings (src/main/resources/application.properties)
 * instead of the test settings, so the Gemini chat model is built by Spring AI's
 * auto-configuration exactly as on the server.
 *
 * Why this test exists: every other context test uses the test settings, which switch the chat
 * model off (spring.ai.model.chat=none). A test that switches a bean off also skips the code that
 * builds it, so a wiring problem there (for example a circular dependency, or the model failing to
 * build when no key is set) would pass every test and only fail on the real deployment.
 *
 * Only outside systems are swapped: PostgreSQL and Redis run in Testcontainers, the AWS and Gemini
 * credentials are dummy values, and nothing calls AWS or Gemini at startup. Demo data seeding stays
 * on, as it is by default in production.
 *
 * The second case starts the app with no Gemini key at all (GOOGLE_GENAI_API_KEY unset), which
 * used to crash startup; the AI endpoint is optional, so the rest of the app must still start.
 */
class ProductionWiringIntegrationTest {

    /** Read only the production file; the test application.properties is not loaded. */
    static final String PRODUCTION_SETTINGS_ONLY =
            "spring.config.location=file:src/main/resources/application.properties";

    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    @SuppressWarnings("resource")
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    static {
        POSTGRES.start();
        REDIS.start();
    }

    static void productionSettingsWithContainers(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("aws.access-key-id", () -> "dummy-access-key");
        registry.add("aws.secret-access-key", () -> "dummy-secret-key");
        registry.add("app.storage.local-folder", () -> "target/startup-test-storage");
    }

    /** Gemini key set: the real GoogleGenAiChatModel is built and the AI service can use it. */
    @Nested
    @SpringBootTest(properties = {
            PRODUCTION_SETTINGS_ONLY,
            "spring.ai.google.genai.api-key=dummy-key-for-startup-test"
    })
    class WithGeminiKey {

        @DynamicPropertySource
        static void properties(DynamicPropertyRegistry registry) {
            productionSettingsWithContainers(registry);
        }

        @Autowired ChatModel chatModel;
        @Autowired AiService aiService;
        @Autowired S3Client s3Client;
        @Autowired SnsClient snsClient;
        @Autowired SesClient sesClient;

        @Test
        void contextStartsWithTheRealGeminiModelAndAwsClients() {
            assertThat(chatModel).isInstanceOf(GoogleGenAiChatModel.class);
            // AiService is @Lazy; asking for the real object proves it can be built from the model.
            assertThat(aiService.toString()).isNotBlank();
            assertThat(s3Client).isNotNull();
            assertThat(snsClient).isNotNull();
            assertThat(sesClient).isNotNull();
        }
    }

    /** No Gemini key (GOOGLE_GENAI_API_KEY unset): AI is optional, so the app must still start. */
    @Nested
    @SpringBootTest(properties = {
            PRODUCTION_SETTINGS_ONLY,
            "spring.ai.google.genai.api-key="
    })
    class WithoutGeminiKey {

        @DynamicPropertySource
        static void properties(DynamicPropertyRegistry registry) {
            productionSettingsWithContainers(registry);
        }

        @Autowired ApplicationContext context;

        @Test
        void contextStartsWithoutAnAiKey_andOnlyTheChatModelIsMissing() {
            // Before OptionalAiKeyEnvironmentPostProcessor this context failed to start with
            // "Incomplete Google GenAI configuration".
            assertThat(context.getBeanNamesForType(ChatModel.class)).isEmpty();
            assertThat(context.getBean(S3Client.class)).isNotNull();
        }
    }
}
