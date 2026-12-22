package com.professionull.presoma.contracts;

import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.exception.SdkException;

@Component
@Profile("postgres")
@EnableScheduling
@ConditionalOnProperty(name = "UPLOAD_CLEANUP_ENABLED", havingValue = "true")
class ExpiredUploadCleanup {
    private static final Logger log = LoggerFactory.getLogger(ExpiredUploadCleanup.class);
    private final JdbcClient db;
    private final UploadStorage storage;
    private final Duration grace;

    ExpiredUploadCleanup(JdbcClient db, UploadStorage storage,
                         @Value("${UPLOAD_CLEANUP_GRACE:PT15M}") String grace) {
        this.db = db;
        this.storage = storage;
        this.grace = Duration.parse(grace);
        if (this.grace.isNegative()) {
            throw new IllegalArgumentException("UPLOAD_CLEANUP_GRACE must not be negative");
        }
    }

    @Scheduled(fixedDelayString = "${UPLOAD_CLEANUP_INTERVAL:PT10M}",
            initialDelayString = "${UPLOAD_CLEANUP_INTERVAL:PT10M}")
    void sweep() {
        Instant quietBefore = Instant.now().minus(grace);
        try (var candidates = storage.cleanupCandidates()) {
            // Listing existing objects also catches PUTs that finish after an earlier sweep.
            candidates.filter(object -> object.lastModified().isBefore(quietBefore))
                    .forEach(this::expireAndDelete);
        } catch (SdkException exception) {
            log.warn("Could not list objects for expired upload cleanup; will retry ({})",
                    exception.getClass().getSimpleName());
        }
    }

    private void expireAndDelete(UploadStorage.CleanupObject object) {
        // This update takes the same row lock as registration and rechecks the status after waiting.
        int expired = db.sql("""
                UPDATE uploads u SET status = 'EXPIRED',
                       updated_at = CASE WHEN u.status = 'ISSUED' THEN CURRENT_TIMESTAMP ELSE u.updated_at END
                WHERE u.storage_bucket = :bucket AND u.object_key = :key
                  AND u.expires_at < CURRENT_TIMESTAMP
                  AND u.status IN ('ISSUED', 'EXPIRED')
                  AND NOT EXISTS (SELECT 1 FROM contract_files f WHERE f.upload_id = u.id)
                """).param("bucket", object.bucket()).param("key", object.objectKey()).update();
        // Retry interrupted registry cleanup without changing CONSUMED (needed for idempotent requests).
        // The shared upload prefix also contains contracts. Never sweep those by age alone.
        if (expired == 0 && !staleRegistryCopy(object)) {
            return;
        }
        try {
            storage.deleteExpired(object);
        } catch (SdkException exception) {
            log.warn("Could not remove an expired upload; will retry ({})", exception.getClass().getSimpleName());
        }
    }

    private boolean staleRegistryCopy(UploadStorage.CleanupObject object) {
        return db.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM uploads u JOIN registry_checks r ON r.upload_id = u.id
                    WHERE u.storage_bucket = :bucket AND u.object_key = :key
                      AND u.status = 'CONSUMED' AND u.expires_at < CURRENT_TIMESTAMP
                      AND (r.status IN ('COMPLETED','FAILED') OR r.created_at < :cutoff)
                      AND NOT EXISTS (SELECT 1 FROM contract_files f WHERE f.upload_id = u.id)
                )
                """).param("bucket", object.bucket()).param("key", object.objectKey())
                .param("cutoff", java.time.OffsetDateTime.now().minusDays(1)).query(Boolean.class).single();
    }
}
