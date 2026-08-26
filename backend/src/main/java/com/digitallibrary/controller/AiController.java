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

    // @Lazy here (not just on AiServiceImpl) is required: AiController itself is an
    // eagerly-created singleton (needed for request mapping), so without @Lazy on this
    // injection point the container would still eagerly resolve the real AiServiceImpl
    // to satisfy this constructor — which needs a ChatModel bean that doesn't exist when
    // spring.ai.model.chat=none (the default without a configured key). @Lazy defers that
    // resolution until the first actual call to /api/admin/ai/ask.
    public AiController(@Lazy AiService aiService) {
        this.aiService = aiService;
    }

    @PostMapping("/ask")
    public ResponseEntity<ApiResponse<AiPromptResponse>> ask(@Valid @RequestBody AiPromptRequest request) {
        String answer = aiService.ask(request.getPrompt());
        return ResponseEntity.ok(ApiResponse.success("AI response generated", new AiPromptResponse(answer)));
    }
}
