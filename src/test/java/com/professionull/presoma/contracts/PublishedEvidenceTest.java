package com.professionull.presoma.contracts;

import com.professionull.presoma.auth.AuthController.Member;
import com.professionull.presoma.auth.AuthService;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PublishedEvidenceTest {
    private final SingleConnectionDataSource source =
            new SingleConnectionDataSource("jdbc:h2:mem:;MODE=PostgreSQL", true);
    private final UUID contract = UUID.randomUUID();
    private final UUID review = UUID.randomUUID();
    private MockMvc mvc;

    @BeforeEach
    void publishMaskedEvidenceOnly() {
        // 원본 파일과 OCR 본문 없이 공개 결과 조회에 필요한 세 테이블만 둔다.
        var db = JdbcClient.create(source);
        db.sql("""
                CREATE TABLE contracts (
                    id UUID PRIMARY KEY, user_id UUID, title TEXT, status TEXT, deleted_at TIMESTAMP,
                    processing_status TEXT, published_review_id UUID)
                """).update();
        db.sql("""
                CREATE TABLE contract_details (
                    id UUID PRIMARY KEY, contract_id UUID, status TEXT, deleted_at TIMESTAMP,
                    extraction_status TEXT, property_type TEXT, property_address_masked TEXT,
                    deposit_amount BIGINT, monthly_rent_amount BIGINT, maintenance_fee_amount BIGINT)
                """).update();
        db.sql("""
                CREATE TABLE contract_reviews (
                    id UUID PRIMARY KEY, contract_id UUID, contract_detail_id UUID, status TEXT,
                    deleted_at TIMESTAMP, result_status TEXT, completed_at TIMESTAMP WITH TIME ZONE,
                    summary TEXT, findings TEXT)
                """).update();

        var owner = UUID.randomUUID();
        var detail = UUID.randomUUID();
        db.sql("INSERT INTO contracts VALUES (?, ?, '가상 계약서', 'ACTIVE', NULL, 'COMPLETED', ?)")
                .params(contract, owner, review).update();
        db.sql("""
                INSERT INTO contract_details (id, contract_id, status, extraction_status, property_address_masked)
                VALUES (?, ?, 'ACTIVE', 'COMPLETED', '가상동 ***호')
                """).params(detail, contract).update();
        db.sql("""
                INSERT INTO contract_reviews
                    (id, contract_id, contract_detail_id, status, result_status, completed_at, findings)
                VALUES (?, ?, ?, 'ACTIVE', 'COMPLETED', CURRENT_TIMESTAMP, ?)
                """).params(review, contract, detail, """
                [{"evidence":[{"page":2,"text":"임대인 ***에게 잔금을 지급한다.","bbox":null}]}]
                """).update();

        var auth = mock(AuthService.class);
        when(auth.currentMember("Bearer owner")).thenReturn(new Member(owner, "소유자"));
        when(auth.currentMember("Bearer other")).thenReturn(new Member(UUID.randomUUID(), "다른 회원"));
        mvc = MockMvcBuilders.standaloneSetup(new ContractQueryController(auth, db, new ObjectMapper())).build();
    }

    @AfterEach
    void closeDatabase() {
        source.destroy();
    }

    @Test
    void ownerCanReadPublishedMaskedEvidenceWithoutTheUpload() throws Exception {
        mvc.perform(get("/api/contracts/{id}/analysis", contract).header("Authorization", "Bearer owner"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.reviewId").value(review.toString()))
                .andExpect(jsonPath("$.data.conditions.propertyAddressMasked").value("가상동 ***호"))
                .andExpect(jsonPath("$.data.findings[0].evidence[0].page").value(2))
                .andExpect(jsonPath("$.data.findings[0].evidence[0].text").value("임대인 ***에게 잔금을 지급한다."));
    }

    @Test
    void anotherMemberCannotRetrieveTheSameEvidence() throws Exception {
        mvc.perform(get("/api/contracts/{id}/analysis", contract).header("Authorization", "Bearer other"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error.code").value("CONTRACT_NOT_FOUND"))
                .andExpect(jsonPath("$.data").doesNotExist());
    }
}
