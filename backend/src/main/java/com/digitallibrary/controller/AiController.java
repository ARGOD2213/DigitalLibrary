package com.digitallibrary.controller;

import com.digitallibrary.dto.ApiResponse;
import com.digitallibrary.dto.AiPromptRequest;
import com.digitallibrary.dto.AiPromptResponse;
import com.digitallibrary.service.AiService;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/ai")
@PreAuthorize("hasRole('ADMIN')")
public class AiController {

    private final AiService aiService;

    // @Lazy: Spring injects a proxy and creates the real AiServiceImpl only on the first
    // call. Without it the app could not start when no AI key is configured
    // (spring.ai.model.chat=none means there is no ChatModel bean to build it from).
    public AiController(@Lazy AiService aiService) {
        this.aiService = aiService;
    }

    @PostMapping("/ask")
    public ResponseEntity<ApiResponse<AiPromptResponse>> ask(@Valid @RequestBody AiPromptRequest request) {
        String answer = aiService.ask(request.getPrompt());
        return ResponseEntity.ok(ApiResponse.success("AI response generated", new AiPromptResponse(answer)));
    }
}
