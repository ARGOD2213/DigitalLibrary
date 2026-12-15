package com.digitallibrary.config;

import org.apache.commons.logging.Log;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;

/**
 * Makes the Gemini key optional at startup.
 *
 * <p>Why: Spring AI's Google GenAI auto-configuration builds its client while the app starts and
 * throws "Incomplete Google GenAI configuration" when no API key is set, so the whole app failed
 * to start whenever GOOGLE_GENAI_API_KEY was missing. The AI endpoint is an optional admin
 * feature, so a missing key must not take down login, catalog and checkout.
 *
 * <p>What it does: if no key is set and nobody chose a chat model explicitly
 * (spring.ai.model.chat), it sets spring.ai.model.chat=none. Then no ChatModel bean is built,
 * AiServiceImpl (which is {@code @Lazy}) is never created, and only the AI endpoint fails when
 * called. Setting the key turns the model on again with no other change.
 *
 * <p>Registered in META-INF/spring.factories; runs after application.properties is loaded.
 */
public class OptionalAiKeyEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String API_KEY_PROPERTY = "spring.ai.google.genai.api-key";
    static final String CHAT_MODEL_PROPERTY = "spring.ai.model.chat";

    private final Log log;

    public OptionalAiKeyEnvironmentPostProcessor(DeferredLogFactory logFactory) {
        this.log = logFactory.getLog(OptionalAiKeyEnvironmentPostProcessor.class);
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (environment.containsProperty(CHAT_MODEL_PROPERTY)) {
            return; // an explicit choice always wins
        }
        String apiKey = environment.getProperty(API_KEY_PROPERTY);
        if (apiKey != null && !apiKey.isBlank()) {
            return; // key present: let Spring AI build the Gemini model
        }
        log.warn("GOOGLE_GENAI_API_KEY is not set: the admin AI endpoint is switched off, the rest of the app starts normally");
        environment.getPropertySources().addLast(
                new MapPropertySource("optionalAiKey", Map.of(CHAT_MODEL_PROPERTY, "none")));
    }

    @Override
    public int getOrder() {
        // After Spring Boot has loaded application.properties and the environment variables.
        return Ordered.LOWEST_PRECEDENCE;
    }
}
