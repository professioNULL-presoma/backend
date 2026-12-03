package com.professionull.presoma.auth;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.professionull.presoma.api.ApiExceptionHandler;
import com.professionull.presoma.contracts.ContractQueryController;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

class AuthHttpTest {
    private static final String SECRET = "test-only-signing-key-for-local-http-tests";
    private final UUID member = UUID.randomUUID();
    private MockMvc mvc;
    private JdbcClient db;
    private String bearer;
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void setUp() {
        db = JdbcClient.create(new DriverManagerDataSource(
                "jdbc:h2:mem:" + member + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1"));
        db.sql("""
                CREATE TABLE users (id UUID, email VARCHAR, nickname VARCHAR, password_hash VARCHAR,
                    status VARCHAR DEFAULT 'ACTIVE', deleted_at TIMESTAMP, last_login_at TIMESTAMP, updated_at TIMESTAMP)
                """).update();
        db.sql("INSERT INTO users(id, nickname) VALUES (?, ?)").params(member, "테스트").update();
        db.sql("""
                CREATE TABLE consent_documents (id UUID, document_type VARCHAR, version VARCHAR,
                    title VARCHAR, content VARCHAR, is_required BOOLEAN, effective_at TIMESTAMP WITH TIME ZONE,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, status VARCHAR DEFAULT 'ACTIVE', deleted_at TIMESTAMP)
                """).update();
        var tokens = new JwtAccessTokens(SECRET);
        bearer = "Bearer " + tokens.issue(member);
        var auth = new AuthService(db, tokens);
        mvc = MockMvcBuilders.standaloneSetup(new AuthController(auth), new ContractQueryController(auth, db, json))
                .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    @AfterEach
    void closeDatabase() {
        db.sql("SHUTDOWN").update();
    }

    @Test
    void existingUserGetsJsonOnWrongPasswordAndATokenOnSuccess() throws Exception {
        String email = "member@example.invalid";
        db.sql("UPDATE users SET email = ?, password_hash = ? WHERE id = ?")
                .params(email, new BCryptPasswordEncoder().encode("correct123"), member).update();
        assertError(post("/api/v1/sessions").contentType("application/json")
                .content("{\"email\":\"member@example.invalid\",\"password\":\"wrong\"}"), 401, "INVALID_CREDENTIALS");
        var response = mvc.perform(post("/api/v1/sessions").contentType("application/json")
                .content("{\"email\":\"member@example.invalid\",\"password\":\"correct123\"}")).andReturn().getResponse();
        assertEquals(201, response.getStatus());
        assertFalse(json.readTree(response.getContentAsByteArray()).at("/data/accessToken").asString().isBlank());
    }

    @Test
    void loginAndFrameworkErrorsReturnJson() throws Exception {
        assertError(post("/api/v1/sessions").contentType("application/json")
                .content("{\"email\":\"unknown@example.invalid\",\"password\":\"wrong\"}"), 401, "INVALID_CREDENTIALS");
        assertError(post("/api/v1/sessions").contentType("application/json").content("{}"), 400, "INVALID_INPUT");
        assertError(post("/api/v1/users").contentType("application/json").content("{"), 400, "INVALID_REQUEST");
        assertError(post("/api/v1/sessions").contentType("text/plain").content("test"), 415, "UNSUPPORTED_MEDIA_TYPE");
        assertError(get("/api/v1/sessions"), 405, "METHOD_NOT_ALLOWED");
        assertError(get("/api/v1/unknown"), 404, "NOT_FOUND");
    }

    @Test
    void contractTermsRequireAnActiveMemberAcrossBothRoutes() throws Exception {
        var contract = "/api/v1/consent-documents?scope=contract";
        assertError(get(contract), 401, "AUTHENTICATION_REQUIRED");
        assertError(get("/api/v1/contracts"), 401, "AUTHENTICATION_REQUIRED");
        assertError(get("/api/auth/me"), 401, "AUTHENTICATION_REQUIRED");
        assertError(get("/api/consent-documents/RESEARCH_USE"), 401, "AUTHENTICATION_REQUIRED");
        assertError(get(contract).header("Authorization", "Bearer broken"), 401, "INVALID_TOKEN");

        var expired = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), new JWTClaimsSet.Builder()
                .issuer("jipsa-backend").subject(member.toString()).expirationTime(Date.from(Instant.EPOCH)).build());
        expired.sign(new MACSigner(SECRET));
        assertError(get(contract).header("Authorization", "Bearer " + expired.serialize()), 401, "TOKEN_EXPIRED");
        db.sql("UPDATE users SET status = 'WITHDRAWN'").update();
        assertError(get(contract).header("Authorization", bearer), 401, "INVALID_TOKEN");
    }

    @Test
    void scopeReturnsOnlyLatestEffectiveDocumentsOfEachType() throws Exception {
        String path = "/api/v1/consent-documents";
        var empty = mvc.perform(get(path).param("scope", "signup")).andReturn().getResponse();
        assertEquals(200, empty.getStatus());
        assertEquals(0, json.readTree(empty.getContentAsByteArray()).at("/data/items").size());
        for (String type : List.of("SIGNUP_PRIVACY", "CONTRACT_PROCESSING", "EXPERT_SHARING", "RESEARCH_USE")) {
            addDocument(type, "old", "2020-01-01", "ACTIVE");
            addDocument(type, "current", "2021-01-01", "ACTIVE");
            addDocument(type, "future", "2099-01-01", "ACTIVE");
            addDocument(type, "inactive", "2022-01-01", "INACTIVE");
        }
        var signup = mvc.perform(get(path).param("scope", "signup")).andReturn().getResponse();
        var docs = json.readTree(signup.getContentAsByteArray()).at("/data/items");
        assertEquals(1, docs.size());
        assertEquals("SIGNUP_PRIVACY", docs.get(0).get("documentType").asString());
        assertEquals("current", docs.get(0).get("version").asString());
        var contract = mvc.perform(get(path).param("scope", "contract").header("Authorization", bearer))
                .andReturn().getResponse();
        var items = json.readTree(contract.getContentAsByteArray()).at("/data/items");
        assertEquals(List.of("CONTRACT_PROCESSING", "EXPERT_SHARING", "RESEARCH_USE"),
                items.valueStream().map(item -> item.get("documentType").asString()).toList());
        assertTrue(items.valueStream().allMatch(item -> item.get("version").asString().equals("current")));
        assertError(get(path), 400, "INVALID_REQUEST");
        assertError(get(path).param("scope", "unknown"), 400, "INVALID_INPUT");
    }

    private void addDocument(String type, String version, String effectiveAt, String status) {
        db.sql("""
                INSERT INTO consent_documents(id, document_type, version, effective_at, status, is_required)
                VALUES (?, ?, ?, CAST(? AS DATE), ?, ?)
                """).params(UUID.randomUUID(), type, version, effectiveAt, status,
                        type.equals("SIGNUP_PRIVACY") || type.equals("CONTRACT_PROCESSING")).update();
    }

    private void assertError(RequestBuilder request, int status, String code) throws Exception {
        var response = mvc.perform(request).andReturn().getResponse();
        assertEquals(status, response.getStatus());
        var body = json.readTree(response.getContentAsByteArray());
        assertFalse(body.get("success").asBoolean());
        assertTrue(body.get("data").isNull());
        assertEquals(code, body.at("/error/code").asString());
        assertFalse(body.at("/error/message").asString().isBlank());
        assertTrue(body.at("/error/details").isArray());
    }
}
