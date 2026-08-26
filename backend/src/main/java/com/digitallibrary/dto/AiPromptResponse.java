package com.digitallibrary.dto;

public class AiPromptResponse {

    private String answer;

    public AiPromptResponse() {}

    public AiPromptResponse(String answer) {
        this.answer = answer;
    }

    public String getAnswer() {
        return answer;
    }

    public void setAnswer(String answer) {
        this.answer = answer;
    }
}
