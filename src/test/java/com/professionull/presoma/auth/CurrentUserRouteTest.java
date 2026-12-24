package com.professionull.presoma.auth;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringJUnitWebConfig(CurrentUserRouteTest.WebConfig.class)
@ActiveProfiles("postgres")
class CurrentUserRouteTest {
    @Configuration
    @EnableWebMvc
    @Import(AuthController.class)
    @ComponentScan(basePackages = "com.professionull.presoma.api", useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(type = FilterType.ANNOTATION, classes = ControllerAdvice.class))
    static class WebConfig {}

    private final UUID id = UUID.randomUUID();
    @MockitoBean
    private AuthService auth;
    @MockitoBean
    private RefreshSessions refreshSessions;
    private MockMvc mvc;

    @BeforeEach
    void setUp(@org.springframework.beans.factory.annotation.Autowired WebApplicationContext context) {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
    }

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
