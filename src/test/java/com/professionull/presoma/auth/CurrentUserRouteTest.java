package com.professionull.presoma.auth;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CurrentUserRouteTest {
    private final UUID id = UUID.randomUUID();
    private final AuthService auth = mock(AuthService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new AuthController(auth)).build();

    @Test
    void bothRoutesReturnTheAuthenticatedMember() throws Exception {
        when(auth.currentMember("Bearer demo")).thenReturn(new AuthController.Member(id, "집사"));
        for (String path : new String[]{"/api/v1/users/" + id, "/api/auth/me"}) {
            mvc.perform(get(path).header("Authorization", "Bearer demo"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.id").value(id.toString()))
                    .andExpect(jsonPath("$.data.nickname").value("집사"));
        }
    }

    @Test
    void anotherMemberIdIsForbidden() throws Exception {
        when(auth.currentMember("Bearer demo")).thenReturn(new AuthController.Member(id, "집사"));
        mvc.perform(get("/api/v1/users/{id}", UUID.randomUUID()).header("Authorization", "Bearer demo"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
    }

    @Test
    void missingTokenIsUnauthorized() throws Exception {
        when(auth.currentMember(null)).thenThrow(AuthException.invalidToken());
        mvc.perform(get("/api/v1/users/{id}", id)).andExpect(status().isUnauthorized());
    }
}
