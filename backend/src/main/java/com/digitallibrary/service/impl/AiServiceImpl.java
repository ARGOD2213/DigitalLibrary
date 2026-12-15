package com.digitallibrary.service.impl;

import com.digitallibrary.service.AiService;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

/**
 * Sends an admin's prompt to the configured chat model (Gemini through Spring AI).
 *
 * <p>{@code @Lazy}: this bean is built only when first used, because it needs a
 * ChatModel bean that does not exist when no AI key is configured. AiController
 * also injects it with {@code @Lazy} for the same reason.
 */
@Service
@Lazy
public class AiServiceImpl implements AiService {

    private final ChatClient chatClient;

    public AiServiceImpl(ChatClient.Builder chatClientBuilder) {
        this.chatClient = chatClientBuilder.build();
    }

    @Override
    public String ask(String prompt) {
        return chatClient.prompt()
                .user(prompt)
                .call()
                .content();
    }
}
