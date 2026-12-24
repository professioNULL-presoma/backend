package com.professionull.presoma.contracts;

import com.professionull.presoma.api.ApiExceptionHandler;
import com.professionull.presoma.auth.AuthController.Member;
import com.professionull.presoma.auth.AuthService;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CheckServiceTest {
    final ObjectMapper json = new ObjectMapper();
    final UUID owner = UUID.randomUUID(), upload = UUID.randomUUID();
    final CheckController.Input input = new CheckController.Input(upload, "가상 주소", 100L, 0L,
            LocalDate.of(2026, 12, 1), Map.of("contract_party", true), null);
    static final String RESPONSE = """
            {"address":"가상 주소","items":[{"id":"title_restriction","status":"missing","passed":null}],
            "score":{"checked":0,"passed":0,"missing":11},"grade":null,"registry_viewed_on":"2026-11-10"}
            """;
    final HikariDataSource source = new HikariDataSource();
    CheckService service;
    JdbcClient db;
    volatile boolean broken;
    String response = RESPONSE;
    final UploadStorage storage = mock(UploadStorage.class);
    final UploadStorage.CleanupObject copy = new UploadStorage.CleanupObject(
            "bucket", "verified-key", "test-etag", java.time.Instant.now());

    @BeforeEach
    void setup() {
        source.setJdbcUrl("jdbc:h2:mem:" + owner + ";MODE=PostgreSQL");
        db = JdbcClient.create(source);
        db.sql("CREATE TABLE users(id UUID PRIMARY KEY)").update();
        db.sql("""
                CREATE TABLE uploads(id UUID PRIMARY KEY, user_id UUID, status VARCHAR, updated_at TIMESTAMP,
                consent_document_id UUID, expires_at TIMESTAMP WITH TIME ZONE, storage_bucket VARCHAR, object_key VARCHAR,
                object_url VARCHAR, display_name VARCHAR, file_type VARCHAR, file_size_bytes BIGINT, deleted_at TIMESTAMP)
                """).update();
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V9__registry_checks.sql"),
                new ClassPathResource("db/migration/V10__check_history_address.sql")).execute(source);
        db.sql("INSERT INTO users VALUES(?)").param(owner).update();
        db.sql("""
                INSERT INTO uploads(id,user_id,status,consent_document_id,expires_at,storage_bucket,object_key,file_type,file_size_bytes)
                VALUES(?,?,'ISSUED',?,?,'bucket','verified-key','application/pdf',100)
                """).params(upload, owner, UUID.randomUUID(), OffsetDateTime.now().plusMinutes(5)).update();
        when(storage.verifyRegistry("bucket", "verified-key", 100L)).thenReturn(copy);
        var uploads = new ContractUploadService(db, storage, null) {
            @Override UUID validateConsent(Set<UUID> ids) { return ids.iterator().next(); }
        };
        var engine = new CheckEngine("", json) {
            @Override void requireConfigured() {}
            @Override JsonNode run(Map<String,Object> body) {
                if (body.containsKey("registry_s3_key") && !"verified-key".equals(body.get("registry_s3_key"))) throw new IllegalArgumentException();
                return validate(json.readTree(broken ? response.replace("null", "true") : response));
            }
        };
        service = new CheckService(db, new DataSourceTransactionManager(source), uploads, storage, engine, json);
    }

    @AfterEach
    void close() { if (service != null) service.close(); source.close(); }

    private CheckService.Detail finish(UUID id) throws Exception {
        for (int i = 0; i < 100; i++) {
            var detail = service.get(owner, id);
            if (!"PROCESSING".equals(detail.status())) return detail;
            Thread.sleep(20);
        }
        throw new AssertionError("job did not finish");
    }

    @Test void rejectsInvalidMoneyBeforeSubmittingCheck() throws Exception {
        var auth = mock(AuthService.class);
        when(auth.currentMember("Bearer test")).thenReturn(new Member(owner, "테스트"));
        var mvc = MockMvcBuilders.standaloneSetup(new CheckController(auth, service))
                .setControllerAdvice(new ApiExceptionHandler()).build();
        for (var field : List.of("otherDeposits", "other_deposits", "deposit", "monthlyRent")) {
            for (var value : List.of("-0.5", "1.5", "-1", "0.0", "1e-1", "\"100\"", "true", "9223372036854775808")) {
                var body = json.createObjectNode().put("address", "가상 주소").put("deposit", 100)
                        .put("monthlyRent", 0).put("contractDate", "2026-12-01");
                body.remove(field);
                var request = body.toString().replace("}", ",\"" + field + "\":" + value + "}");
                mvc.perform(post("/api/v1/checks").header("Authorization", "Bearer test")
                                .contentType("application/json").content(request))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));
            }
        }
        assertTrue(service.history(owner, 0, 10).items().isEmpty());
    }

    @Test void distinguishesUnknownOtherDepositsFromConfirmedZero() {
        var base = """
                {"address":"가상 주소","deposit":100,"monthlyRent":0,"contractDate":"2026-12-01"}
                """;
        for (var field : List.of("otherDeposits", "other_deposits")) {
            for (var value : List.of("null", "0", "120000000")) {
                var request = base.replace("}", ",\"" + field + "\":" + value + "}");
                var body = CheckService.payload(json.readValue(request, CheckController.Input.class));
                if ("null".equals(value)) assertFalse(body.containsKey("other_deposits"));
                else assertEquals(Long.valueOf(value), body.get("other_deposits"));
            }
        }
        assertFalse(CheckService.payload(json.readValue(base, CheckController.Input.class))
                .containsKey("other_deposits"));
    }

    @Test void savesOnceAndScopesByUser() throws Exception {
        UUID other = UUID.randomUUID();
        assertThrows(UploadException.class, () -> service.submit(other, input));
        var id = service.submit(owner, input).checkId();
        assertEquals(id, service.submit(owner, input).checkId());
        var detail = finish(id);
        assertEquals("COMPLETED", detail.status());
        assertEquals(input.address(), detail.address());
        verify(storage, timeout(1000).times(1)).removeRegistryCopy(copy);
        assertFalse(detail.result().has("address"));
        assertEquals("2026-11-10", detail.result().path("registry_viewed_on").asString());
        assertEquals(1, service.history(owner, 0, 10).items().size());
        assertEquals(input.address(), service.history(owner, 0, 10).items().getFirst().address());
        assertTrue(service.history(other, 0, 10).items().isEmpty());
        assertThrows(UploadException.class, () -> service.get(other, id));
        var changed = new CheckController.Input(upload, "다른 주소", 100L, 0L, input.contractDate(), Map.of(), null);
        assertEquals(409, assertThrows(UploadException.class, () -> service.submit(owner, changed)).status().value());
    }

    @Test void historyReadsOnlyTheOwnersSubmittedAddressAfterLogin() throws Exception {
        var auth = mock(AuthService.class);
        when(auth.currentMember("Bearer before")).thenReturn(new Member(owner, "가상"));
        when(auth.currentMember("Bearer after")).thenReturn(new Member(owner, "가상"));
        when(auth.currentMember("Bearer other")).thenReturn(new Member(UUID.randomUUID(), "다른 계정"));
        var mvc = MockMvcBuilders.standaloneSetup(new CheckController(auth, service))
                .setControllerAdvice(new ApiExceptionHandler()).build();
        var address = "가상시 예시로 1 101동 0101호";
        var basic = new CheckController.Input(null, " " + address + " ", 100L, 0L, input.contractDate(), null, null);
        var receipt = mvc.perform(post("/api/v1/checks").header("Authorization", "Bearer before")
                        .contentType("application/json").content(json.writeValueAsString(basic)))
                .andExpect(status().isAccepted()).andReturn().getResponse();
        var id = UUID.fromString(json.readTree(receipt.getContentAsByteArray()).path("checkId").asString());
        assertFalse(finish(id).result().has("address"));
        mvc.perform(get("/api/v1/checks/{id}", id).header("Authorization", "Bearer after"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(jsonPath("$.address").value(address))
                .andExpect(jsonPath("$.result.address").doesNotExist())
                .andExpect(jsonPath("$.deposit").doesNotExist());
        db.sql("INSERT INTO registry_checks(id,user_id,input_hash,status,created_at) VALUES(?,?,?,'FAILED',?)")
                .params(UUID.randomUUID(), owner, "old", OffsetDateTime.now().minusDays(1)).update();
        mvc.perform(get("/api/v1/checks?size=1").header("Authorization", "Bearer after"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(jsonPath("$.items[0].checkId").value(id.toString()))
                .andExpect(jsonPath("$.items[0].address").value(address))
                .andExpect(jsonPath("$.items[0].result").doesNotExist())
                .andExpect(jsonPath("$.items[0].inputHash").doesNotExist())
                .andExpect(jsonPath("$.hasNext").value(true));
        mvc.perform(get("/api/v1/checks?page=1&size=1").header("Authorization", "Bearer after"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].address").doesNotExist())
                .andExpect(jsonPath("$.items[0].status").value("FAILED"))
                .andExpect(jsonPath("$.hasNext").value(false));
        mvc.perform(get("/api/v1/checks").header("Authorization", "Bearer other"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
        mvc.perform(get("/api/v1/checks/{id}", id).header("Authorization", "Bearer other"))
                .andExpect(status().isNotFound());
    }

    @Test void retainsLegalReferencesOnResultLookup() throws Exception {
        response = RESPONSE.replace("\"passed\":null", """
                "passed":null,"law_refs":[{"law_name":"가상법","article":"제1조","title":"가상 제목",
                "text":"가상 조문","effective_date":"20261201","url":"https://example.org/law"}],
                "precedents":["가상사건번호"]
                """);
        var detail = finish(service.submit(owner, input).checkId());
        assertEquals("COMPLETED", detail.status());
        var item = detail.result().path("items").get(0);
        assertEquals(json.readTree(response).path("items").get(0), item);
        assertTrue(detail.result().path("grade").isNull());
        assertFalse(detail.result().has("address"));
    }

    @Test void invalidEngineResultNeverPasses() throws Exception {
        broken = true;
        var result = finish(service.submit(owner, input).checkId());
        assertEquals("FAILED", result.status());
        verify(storage, timeout(1000)).removeRegistryCopy(copy);
        assertNull(result.result());
        assertEquals(input.address(), service.history(owner, 0, 10).items().getFirst().address());
        assertEquals("CHECK_FAILED", result.failure().get("code"));
    }

    @Test void mapsRequestAndRejectsUnknownKeys() {
        var payload = CheckService.payload(input);
        assertEquals("2026-12-01", payload.get("contract_date"));
        assertEquals(input.userChecks(), payload.get("user_checks"));
        var invalid = new CheckController.Input(upload, "예시", 1L, 0L, input.contractDate(), Map.of("unknown", true), null);
        assertThrows(UploadException.class, () -> CheckService.payload(invalid));
    }

    @Test void rejectsInflatedScore() {
        assertThrows(IllegalArgumentException.class, () ->
                CheckEngine.validate(json.readTree(RESPONSE.replace("\"passed\":0", "\"passed\":1"))));
    }

    @Test void rejectedQueueRemovesFile() {
        service.close();
        assertEquals("FAILED", service.submit(owner, input).status());
        verify(storage).removeRegistryCopy(copy);
    }

    @Test void refusedFileDoesNotCreateAnalysis() {
        when(storage.verifyRegistry("bucket", "verified-key", 100L))
                .thenThrow(UploadException.invalidFile("REGISTRY_MASKING_REQUIRED", "마스킹 필요"));
        assertEquals(422, assertThrows(UploadException.class, () -> service.submit(owner, input)).status().value());
        assertTrue(service.history(owner, 0, 10).items().isEmpty());
    }

    private static byte[] pdf(String... pages) throws Exception {
        try (var doc = new org.apache.pdfbox.pdmodel.PDDocument()) {
            var font = new org.apache.pdfbox.pdmodel.font.PDType1Font(
                    org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA);
            for (String line : pages) {
                var page = new org.apache.pdfbox.pdmodel.PDPage();
                doc.addPage(page);
                try (var stream = new org.apache.pdfbox.pdmodel.PDPageContentStream(doc, page)) {
                    stream.beginText();
                    stream.setFont(font, 12);
                    stream.newLineAtOffset(30, 700);
                    stream.showText(line);
                    stream.endText();
                }
            }
            var out = new java.io.ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test void registryMaskingOnEveryPage() throws Exception {
        for (String join : List.of("-", "", " - ")) {
            var data = pdf("example", "1 990231" + join + "1000000 2");
            var error = assertThrows(UploadException.class, () -> ContractFileFormat.verifyRegistry(data));
            assertEquals("REGISTRY_MASKING_REQUIRED", error.code());
            assertFalse(error.getMessage().contains("990231"));
            ContractFileFormat.verify(ContractUploadService.PDF, data);
        }
        ContractFileFormat.verifyRegistry(pdf("test 990231-1******", "12345678901234"));
        assertEquals("REGISTRY_TEXT_REQUIRED", assertThrows(UploadException.class,
                () -> ContractFileFormat.verifyRegistry(pdf("example", ""))).code());
    }

    @Test void retryOnlyCleansRegistryUploadsAndPreservesDuplicateReceipt() throws Exception {
        db.sql("CREATE TABLE contract_files(upload_id UUID)").update();
        var id = service.submit(owner, input).checkId();
        assertEquals("COMPLETED", finish(id).status());
        db.sql("UPDATE uploads SET expires_at=?").param(OffsetDateTime.now().minusHours(1)).update();
        var old = new UploadStorage.CleanupObject("bucket", "verified-key", "etag", java.time.Instant.EPOCH);
        var cleanup = new ExpiredUploadCleanup(db, storage, "PT15M");
        when(storage.cleanupCandidates()).thenAnswer(call -> java.util.stream.Stream.of(old));
        db.sql("INSERT INTO contract_files VALUES(?)").param(upload).update();
        cleanup.sweep();
        verify(storage, never()).deleteExpired(any());
        db.sql("DELETE FROM contract_files").update();
        cleanup.sweep();
        verify(storage).deleteExpired(old);
        assertEquals(id, service.submit(owner, input).checkId());
    }

    @Test void noUploadProducesBasicResultWithoutStorage() throws Exception {
        var basic = new CheckController.Input(null, "가상 주소", 1L, 0L, input.contractDate(), null, 0L);
        assertEquals(0L, CheckService.payload(basic).get("other_deposits"));
        assertFalse(CheckService.payload(input).containsKey("other_deposits"));
        var detail = finish(service.submit(owner, basic).checkId());
        assertEquals("COMPLETED", detail.status());
        assertTrue(detail.result().path("grade").isNull());
        verifyNoInteractions(storage);
        var invalid = new CheckController.Input(null, "가상 주소", 1L, 0L, input.contractDate(), null, -1L);
        assertThrows(UploadException.class, () -> service.submit(owner, invalid));
    }

    @Test void validatesGradeAgainstRegistryCoverage() {
        var checked = RESPONSE.replace("\"missing\",\"passed\":null", "\"checked\",\"passed\":true")
                .replace("\"checked\":0,\"passed\":0,\"missing\":11", "\"checked\":1,\"passed\":1,\"missing\":10");
        assertThrows(IllegalArgumentException.class, () -> CheckEngine.validate(json.readTree(checked)));
        var graded = checked.replace("\"grade\":null", "\"grade\":\"확인 필요\"");
        assertEquals("확인 필요", CheckEngine.validate(json.readTree(graded)).path("grade").asString());
        assertThrows(IllegalArgumentException.class, () ->
                CheckEngine.validate(json.readTree(RESPONSE.replace("\"grade\":null,", ""))));
        assertThrows(IllegalArgumentException.class, () ->
                CheckEngine.validate(json.readTree(graded.replace("title_restriction", "illegal_building"))));
    }

    @Test void purposeIsolationBeforeS3Read() {
        String base = "incoming/";
        String contract = UploadStorage.uploadKey(base, upload, false);
        String registry = UploadStorage.uploadKey(base, upload, true);
        assertEquals(base + upload, contract);
        assertEquals("incoming/registry/" + upload, registry);
        assertTrue(UploadStorage.matchesPurpose(base, contract, false));
        assertTrue(UploadStorage.matchesPurpose(base, registry, true));
        assertFalse(UploadStorage.matchesPurpose(base, registry, false));
        assertFalse(UploadStorage.matchesPurpose(base, contract, true));
        assertFalse(UploadStorage.matchesPurpose(base, "incoming/registry/../x", true));
        assertFalse(UploadStorage.matchesPurpose(base, "other/registry/" + upload, true));
    }

    @Test void registryGrantRequiresPdf() throws Exception {
        var auth = mock(com.professionull.presoma.auth.AuthService.class);
        when(auth.currentMember("Bearer test")).thenReturn(
                new com.professionull.presoma.auth.AuthController.Member(owner, "테스트"));
        var uploads = new ContractUploadService(db, storage, null);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders
                .standaloneSetup(new ContractUploadController(auth, uploads))
                .setControllerAdvice(new com.professionull.presoma.api.ApiExceptionHandler()).build();
        for (String purpose : List.of("registry", "unknown")) {
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                    .post("/api/v1/uploads").param("purpose", purpose).header("Authorization", "Bearer test")
                    .contentType("application/json").content("{\"fileType\":\"image/jpeg\"}"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest());
        }
        verifyNoInteractions(storage);
    }

    @Test void registryGrantStoresAndReturnsDedicatedKey() {
        var uploads = new ContractUploadService(db, storage, null) {
            @Override UUID validateConsent(Set<UUID> ids) { return ids.iterator().next(); }
        };
        when(storage.sign(any(), eq("application/pdf"), eq(100L), eq("test"), anyBoolean()))
                .thenAnswer(call -> {
                    String key = UploadStorage.uploadKey("incoming/", call.getArgument(0), call.getArgument(4));
                    return new UploadStorage.SignedGrant("bucket", key, "https://example.org/",
                            "https://example.org/" + key, Map.of("key", key), OffsetDateTime.now().plusMinutes(5));
                });
        db.sql("ALTER TABLE uploads ADD agreed_at TIMESTAMP").update();
        var req = new ContractUploadController.UploadRequest("test.pdf", "application/pdf", 100L,
                UUID.randomUUID(), true, "test");
        var grant = uploads.issueRegistry(owner, req);
        String key = "incoming/registry/" + grant.uploadId();
        assertEquals(key, grant.fields().get("key"));
        assertEquals(key, db.sql("SELECT object_key FROM uploads WHERE id=?")
                .param(grant.uploadId()).query(String.class).single());
        var old = uploads.issue(owner, req);
        assertEquals("incoming/" + old.uploadId(), old.fields().get("key"));
    }
}
