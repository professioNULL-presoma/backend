package com.professionull.presoma.contracts;

import com.professionull.presoma.api.ApiExceptionHandler;
import com.professionull.presoma.auth.AuthController.Member;
import com.professionull.presoma.auth.AuthService;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ContractHttpErrorTest {
    @Test
    void uploadValidationAndConflictsUseTheSharedEnvelope() throws Exception {
        var auth = mock(AuthService.class);
        var uploads = mock(ContractUploadService.class);
        var user = UUID.randomUUID();
        when(auth.currentMember("Bearer test")).thenReturn(new Member(user, "테스트"));
        when(uploads.issue(eq(user), any())).thenThrow(UploadException.invalid("fileType", "파일 형식을 확인해 주세요."));
        when(uploads.register(eq(user), any())).thenThrow(UploadException.changedConsent());
        var mvc = MockMvcBuilders.standaloneSetup(new ContractUploadController(auth, uploads))
                .setControllerAdvice(new ApiExceptionHandler()).build();
        mvc.perform(post("/api/v1/uploads").header("Authorization", "Bearer test").contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.error.details[0].field").value("fileType"));
        mvc.perform(post("/api/v1/contracts").header("Authorization", "Bearer test").contentType("application/json").content("{}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("CONSENT_VERSION_CHANGED"));
    }
}
