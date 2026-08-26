package com.digitallibrary.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public class AiPromptRequest {

    @NotBlank(message = "Prompt is required")
    @Size(max = 500, message = "Prompt must be at most 500 characters")
    private String prompt;

    public AiPromptRequest() {}

    public AiPromptRequest(String prompt) {
        this.prompt = prompt;
    }

    public String getPrompt() {
        return prompt;
    }

    public void setPrompt(String prompt) {
        this.prompt = prompt;
    }
}
