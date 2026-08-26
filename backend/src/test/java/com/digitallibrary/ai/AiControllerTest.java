package com.digitallibrary.ai;

import com.digitallibrary.BaseIntegrationTest;
import com.digitallibrary.dto.AiPromptRequest;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.service.AiService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.http.MediaType;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

public class AiControllerTest extends BaseIntegrationTest {

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private AiService aiService;

    @Test
    void ask_WithAdminToken_ShouldReturn200AndAnswer() throws Exception {
        when(aiService.ask(anyString())).thenReturn("mocked answer");

        AppUser admin = createUser("aiadmin@example.com", "ROLE_ADMIN");
        String adminToken = tokenFor(admin);

        AiPromptRequest request = new AiPromptRequest("What is Spring AI?");

        mockMvc.perform(post("/api/admin/ai/ask")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.answer").value("mocked answer"));
    }

    @Test
    void ask_WithUserToken_ShouldReturn403Forbidden() throws Exception {
        AppUser user = createUser("aiuser@example.com", "ROLE_USER");
        String userToken = tokenFor(user);

        AiPromptRequest request = new AiPromptRequest("What is Spring AI?");

        mockMvc.perform(post("/api/admin/ai/ask")
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isForbidden());
    }

    @Test
    void ask_WithoutToken_ShouldReturn401Unauthorized() throws Exception {
        AiPromptRequest request = new AiPromptRequest("What is Spring AI?");

        mockMvc.perform(post("/api/admin/ai/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isUnauthorized());
    }
}
