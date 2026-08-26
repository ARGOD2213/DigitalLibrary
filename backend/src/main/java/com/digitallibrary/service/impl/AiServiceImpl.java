package com.digitallibrary.service.impl;

import com.digitallibrary.service.AiService;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

// @Lazy defers constructing this bean (and therefore resolving its ChatClient.Builder ->
// ChatModel dependency) until something actually calls it. Belt-and-braces alongside the
// @Lazy on AiController's constructor parameter (the fix that actually matters today,
// since AiController is this bean's only current consumer): without @Lazy at the
// injection point too, the container still eagerly resolves this bean to satisfy a
// non-lazy consumer's construction, which fails whenever no ChatModel bean exists —
// i.e. whenever spring.ai.model.chat=none, the default with no Google GenAI key
// configured (see application-local.properties / test application.properties). Keeping
// @Lazy here as well protects any future non-lazy consumer of AiService from the same trap.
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
