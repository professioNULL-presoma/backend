package com.professionull.presoma.contracts;

import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
@Profile("postgres")
class CheckService {
    private static final Set<String> KEYS = Set.of("contract_party", "deposit_account", "tax_arrears", "landlord_hug_list");
    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final ContractUploadService uploads;
    private final UploadStorage storage;
    private final CheckEngine engine;
    private final ObjectMapper json;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(12), Thread.ofPlatform().name("registry-check-", 0).factory());

    CheckService(JdbcClient db, PlatformTransactionManager manager, ContractUploadService uploads,
                 UploadStorage storage, CheckEngine engine, ObjectMapper json) {
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        this.uploads = uploads;
        this.storage = storage;
        this.engine = engine;
        this.json = json;
    }

    @PreDestroy
    void close() { workers.shutdownNow(); }

    record Receipt(UUID checkId, String status) {}
    record Detail(UUID checkId, String status, String address, JsonNode result, Map<String, String> failure) {}
    record Summary(UUID checkId, String status, OffsetDateTime createdAt, String address) {}
    record History(List<Summary> items, int page, int size, boolean hasNext) {}
    private record Job(Receipt receipt, UploadStorage.CleanupObject copy) {}

    private static UploadException notFound() {
        return new UploadException(HttpStatus.NOT_FOUND, "NOT_FOUND", "요청한 자료를 찾을 수 없어요.");
    }

    static Map<String, Object> payload(CheckController.Input req) {
        if (req.address() == null || req.address().isBlank() || req.address().length() > 500
                || req.deposit() == null || req.deposit() < 0 || req.monthlyRent() == null || req.monthlyRent() < 0
                || req.contractDate() == null || (req.userChecks() != null && !KEYS.containsAll(req.userChecks().keySet()))) {
            throw UploadException.invalid("check", "파일과 계약 조건, 확인 항목을 확인해 주세요.");
        }
        if (req.otherDeposits() != null && req.otherDeposits() < 0)
            throw UploadException.invalid("otherDeposits", "다른 임차인 보증금은 0원 이상이어야 합니다.");
        Map<String, Object> body = new TreeMap<>();
        if (req.otherDeposits() != null) body.put("other_deposits", req.otherDeposits());
        body.put("address", req.address().strip());
        body.put("deposit", req.deposit());
        body.put("monthly_rent", req.monthlyRent());
        body.put("contract_date", req.contractDate().toString());
        body.put("user_checks", req.userChecks() == null ? Map.of() : new TreeMap<>(req.userChecks()));
        return body;
    }

    private String fingerprint(Map<String, Object> body) {
        try {
            byte[] bytes = json.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    Receipt submit(UUID user, CheckController.Input req) {
        var body = payload(req);
        var hash = fingerprint(body);
        // Dispatch only after the upload lock and insert have committed.
        Job job = tx.execute(s -> claim(user, req.uploadId(), hash, req.address().strip()));
        if (req.uploadId() == null || job.copy() != null) {
            if (job.copy() != null) body.put("registry_s3_key", job.copy().objectKey());
            UUID id = job.receipt().checkId();
            try {
                workers.execute(() -> process(id, body, job.copy()));
            } catch (RejectedExecutionException ex) {
                if (job.copy() != null) storage.removeRegistryCopy(job.copy());
                fail(id);
                return new Receipt(id, "FAILED");
            }
        }
        return job.receipt();
    }

    private Job claim(UUID user, UUID uploadId, String hash, String address) {
        if (uploadId == null) {
            engine.requireConfigured();
            UUID id = UUID.randomUUID();
            db.sql("INSERT INTO registry_checks(id,user_id,input_hash,address,status) VALUES(?,?,?,?,'PROCESSING')")
                    .params(id, user, hash, address).update();
            return new Job(new Receipt(id, "PROCESSING"), null);
        }
        var file = uploads.lockUploads(user, List.of(uploadId)).get(uploadId);
        if (file == null) throw notFound();
        if ("CONSUMED".equals(file.status())) {
            var previous = db.sql("SELECT id,status FROM registry_checks WHERE user_id=? AND upload_id=? AND input_hash=?")
                    .params(user, uploadId, hash)
                    .query((rs, n) -> new Receipt(rs.getObject(1, UUID.class), rs.getString(2))).optional()
                    .orElseThrow(() -> UploadException.conflict("UPLOAD_ALREADY_USED", "이미 사용한 파일입니다."));
            return new Job(previous, null);
        }
        if (!"ISSUED".equals(file.status()) || !file.expiresAt().isAfter(OffsetDateTime.now()))
            throw UploadException.conflict("UPLOAD_EXPIRED", "파일을 다시 올려 주세요.");
        if (!ContractUploadService.PDF.equals(file.fileType())) throw UploadException.unsupportedType();
        if (file.bucket() == null || file.objectKey().isBlank()) throw UploadException.notReady();
        engine.requireConfigured();
        uploads.validateConsent(Set.of(file.consentId()));
        var copy = storage.verifyRegistry(file.bucket(), file.objectKey(), file.fileSizeBytes());
        UUID id = UUID.randomUUID();
        db.sql("INSERT INTO registry_checks(id,user_id,upload_id,input_hash,address,status) VALUES(?,?,?,?,?,'PROCESSING')")
                .params(id, user, uploadId, hash, address).update();
        db.sql("UPDATE uploads SET status='CONSUMED',updated_at=CURRENT_TIMESTAMP WHERE id=?").param(uploadId).update();
        return new Job(new Receipt(id, "PROCESSING"), copy);
    }

    private void process(UUID id, Map<String, Object> body, UploadStorage.CleanupObject copy) {
        try {
            String result = json.writeValueAsString(engine.run(body));
            db.sql("UPDATE registry_checks SET status='COMPLETED',result=? WHERE id=? AND status='PROCESSING'")
                    .params(result, id).update();
        } catch (RuntimeException ex) {
            fail(id);
        } finally {
            if (copy != null) storage.removeRegistryCopy(copy);
        }
    }

    private void fail(UUID id) {
        db.sql("UPDATE registry_checks SET status='FAILED' WHERE id=? AND status='PROCESSING'").param(id).update();
    }

    // Recover interrupted work on read, including a restart between commit and dispatch.
    private void expire(UUID user) {
        db.sql("UPDATE registry_checks SET status='FAILED' WHERE user_id=? AND status='PROCESSING' AND created_at < ?")
                .params(user, OffsetDateTime.now().minusMinutes(10)).update();
    }

    Detail get(UUID user, UUID id) {
        expire(user);
        return db.sql("SELECT status,result,address FROM registry_checks WHERE user_id=? AND id=?").params(user, id)
                .query((rs, n) -> {
                    String status = rs.getString(1);
                    String result = rs.getString(2);
                    return new Detail(id, status, rs.getString("address"), result == null ? null : json.readTree(result),
                            "FAILED".equals(status) ? Map.of("code", "CHECK_FAILED", "message", "확인을 완료하지 못했습니다.") : null);
                }).optional().orElseThrow(CheckService::notFound);
    }

    History history(UUID user, int page, int size) {
        if (page < 0 || size < 1 || size > 100) throw UploadException.invalid("page", "조회 범위를 확인해 주세요.");
        expire(user);
        var list = db.sql("SELECT id,status,created_at,address FROM registry_checks WHERE user_id=? ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?")
                .params(user, size + 1, (long) page * size)
                .query((rs, n) -> new Summary(rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getObject(3, OffsetDateTime.class), rs.getString("address"))).list();
        return new History(list.subList(0, Math.min(size, list.size())), page, size, list.size() > size);
    }
}
