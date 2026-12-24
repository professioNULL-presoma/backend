package com.professionull.presoma.contracts;

import com.professionull.presoma.contracts.ContractOcrJob.OcrCompleted;
import java.sql.Connection;
import java.time.Duration;
import java.util.Properties;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

// Set this to a disposable local PostgreSQL JDBC URL. Each test migrates its own schema.
@EnabledIfEnvironmentVariable(named = "PRESOMA_TEST_POSTGRES_URL", matches = ".+")
class ContractExtractionDatabaseTest {
    private final String schema = "extract_test_" + UUID.randomUUID().toString().replace("-", "");
    private final DriverManagerDataSource source = new DriverManagerDataSource();
    private JdbcClient db;
    private ContractAnalysisDeadline deadline;
    private DataSourceTransactionManager transactions;
    private UUID user;

    @BeforeEach
    void migrate() {
        source.setUrl(System.getenv("PRESOMA_TEST_POSTGRES_URL"));
        var properties = new Properties();
        properties.setProperty("currentSchema", schema);
        source.setConnectionProperties(properties);
        Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).load().migrate();
        db = JdbcClient.create(source);
        transactions = new DataSourceTransactionManager(source);
        deadline = new ContractAnalysisDeadline(db, transactions, Duration.ofSeconds(30), true);
        user = db.sql("""
                INSERT INTO users(email,password_hash,nickname) VALUES ('fixture@example.test','fixture','fixture')
                RETURNING id
                """).query(UUID.class).single();
    }

    @AfterEach
    void dropTestSchema() {
        JdbcClient.create(source).sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
    }

    @Test
    void resultRowLockCannotExtendTheExtractionBudget() throws Exception {
        var attempt = attempt();
        var client = mock(FastApiExtractClient.class);
        var job = new ContractExtractJob(db, transactions, Runnable::run, client, deadline, event -> {}, false);
        try (Connection blocker = source.getConnection()) {
            blocker.setAutoCommit(false);
            when(client.extract(any(), any())).thenAnswer(invocation -> {
                try (var lock = blocker.prepareStatement("SELECT id FROM contract_details WHERE ocr_result_id=? FOR UPDATE")) {
                    lock.setObject(1, attempt.attemptId());
                    try (var result = lock.executeQuery()) {
                        assertThat(result.next()).isTrue();
                    }
                }
                // Keep a short, deterministic budget after the reservation and mock startup.
                db.sql("UPDATE ocr_results SET created_at=clock_timestamp()-interval '29 seconds' WHERE id=:id")
                        .param("id", attempt.attemptId()).update();
                return new ObjectMapper().readTree("{\"deposit_amount\":5000000,\"meta\":{\"extraction_version\":1}}");
            });
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> job.afterOcr(attempt));
            blocker.rollback();
        }
        deadline.recover();
        assertThat(status(attempt)).isEqualTo("FAILED");
        assertThat(db.sql("""
                SELECT extraction_status='FAILED' AND deposit_amount IS NULL FROM contract_details WHERE ocr_result_id=:id
                """).param("id", attempt.attemptId()).query(Boolean.class).single()).isTrue();
    }

    @Test
    void aFailedRecoveryRollsBackOnlyItsOwnAttemptAndIsRetried() {
        var blocked = attempt();
        var healthy = attempt();
        for (var attempt : new OcrCompleted[]{blocked, healthy}) {
            db.sql("UPDATE ocr_results SET created_at=clock_timestamp()-interval '1 hour' WHERE id=:id")
                    .param("id", attempt.attemptId()).update();
            db.sql("""
                    INSERT INTO contract_details(contract_id,ocr_result_id,revision_no,extraction_status)
                    VALUES (:contract,:attempt,1,'PROCESSING')
                    """).param("contract", attempt.contractId()).param("attempt", attempt.attemptId()).update();
        }
        // Fail the final write, after the same transaction has already updated the detail.
        db.sql("ALTER TABLE contracts ADD CONSTRAINT reject_one_failure CHECK "
                + "(id <> '" + blocked.contractId() + "' OR processing_status <> 'FAILED')").update();
        deadline.recover();
        assertThat(status(healthy)).isEqualTo("FAILED");
        assertThat(status(blocked)).isEqualTo("EXTRACTING");
        assertThat(db.sql("SELECT extraction_status FROM contract_details WHERE ocr_result_id=:id")
                .param("id", blocked.attemptId()).query(String.class).single()).isEqualTo("PROCESSING");
        db.sql("ALTER TABLE contracts DROP CONSTRAINT reject_one_failure").update();
        deadline.recover();
        assertThat(status(blocked)).isEqualTo("FAILED");
    }

    @Test
    void reviewRowLockCannotPublishAfterTheDeadline() throws Exception {
        var attempt = attempt();
        var detail = db.sql("""
                INSERT INTO contract_details(contract_id,ocr_result_id,revision_no,extraction_status,deposit_amount)
                VALUES (:contract,:attempt,1,'COMPLETED',5000000) RETURNING id
                """).param("contract", attempt.contractId()).param("attempt", attempt.attemptId()).query(UUID.class).single();
        ContractAnalysisState.updateContract(db, attempt.contractId(), "REVIEWING");
        var json = new ObjectMapper();
        var event = new ContractExtractJob.ExtractCompleted(attempt.contractId(), attempt.attemptId(), detail,
                "[{}]", json.readTree("{}"));
        var client = mock(FastApiReviewClient.class);
        var job = new ContractReviewJob(db, transactions, Runnable::run, client, deadline);
        try (var blocker = source.getConnection()) {
            blocker.setAutoCommit(false);
            when(client.review(any(), any(), any())).thenAnswer(invocation -> {
                try (var lock = blocker.prepareStatement("SELECT id FROM contract_reviews WHERE contract_detail_id=? FOR UPDATE")) {
                    lock.setObject(1, detail);
                    try (var result = lock.executeQuery()) {
                        assertThat(result.next()).isTrue();
                    }
                }
                db.sql("UPDATE ocr_results SET created_at=clock_timestamp()-interval '29 seconds' WHERE id=:id")
                        .param("id", attempt.attemptId()).update();
                return json.readTree("""
                        {"summary":"fixture","findings":[],"meta":{"model_name":"test","model_version":"1","prompt_version":1}}
                        """);
            });
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> job.onExtractCompleted(event));
            blocker.rollback();
        }
        deadline.recover();
        assertThat(status(attempt)).isEqualTo("FAILED");
        assertThat(db.sql("""
                SELECT d.extraction_status='COMPLETED' AND d.deposit_amount=5000000
                       AND r.result_status='FAILED' AND r.summary IS NULL AND c.published_review_id IS NULL
                FROM contract_reviews r JOIN contract_details d ON r.contract_detail_id=d.id
                JOIN contracts c ON c.id=d.contract_id WHERE d.id=:detail
                """).param("detail", detail).query(Boolean.class).single()).isTrue();
    }

    private OcrCompleted attempt() {
        UUID contract = db.sql("""
                INSERT INTO contracts(user_id,processing_status) VALUES (:user,'EXTRACTING') RETURNING id
                """).param("user", user).query(UUID.class).single();
        UUID ocr = db.sql("""
                INSERT INTO ocr_results(contract_id,attempt_no,processing_status,pages)
                VALUES (:contract,1,'COMPLETED','[{"page":1}]') RETURNING id
                """).param("contract", contract).query(UUID.class).single();
        return new OcrCompleted(contract, ocr);
    }

    private String status(OcrCompleted attempt) {
        return db.sql("SELECT processing_status FROM contracts WHERE id=:id")
                .param("id", attempt.contractId()).query(String.class).single();
    }
}
