package com.professionull.presoma.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("postgres")
class RefreshSessions {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final JdbcClient db;
    private final JwtAccessTokens accessTokens;

    RefreshSessions(JdbcClient db, JwtAccessTokens accessTokens) {
        this.db = db;
        this.accessTokens = accessTokens;
    }

    @Transactional
    public Grant create(UUID userId, String previousToken) {
        if (hasToken(previousToken)) {
            lockByToken(hash(previousToken)).ifPresent(session -> revoke(session.id()));
        }
        UUID id = UUID.randomUUID();
        String token = newToken();
        String hash = hash(token);
        OffsetDateTime expiresAt = OffsetDateTime.now(ZoneOffset.UTC).plusDays(30);
        db.sql("""
                INSERT INTO refresh_sessions (id, user_id, current_token_hash, expires_at)
                VALUES (:id, :userId, :hash, :expiresAt)
                """).param("id", id).param("userId", userId).param("hash", hash)
                .param("expiresAt", expiresAt).update();
        remember(id, hash);
        return new Grant(id, token, expiresAt);
    }

    @Transactional
    public Optional<Renewal> refresh(UUID sessionId, String token) {
        if (sessionId == null || !hasToken(token)) return Optional.empty();
        String hash = hash(token);
        var existing = lockByToken(hash).filter(session -> session.id().equals(sessionId));
        if (existing.isEmpty()) return Optional.empty();
        StoredSession session = existing.get();
        if (session.revoked() || !session.expiresAt().isAfter(OffsetDateTime.now(ZoneOffset.UTC))) {
            return Optional.empty();
        }
        if (!hash.equals(session.currentHash())) {
            // A previously rotated token was reused. Revoke its entire session.
            revoke(sessionId);
            return Optional.empty();
        }
        boolean active = db.sql("""
                SELECT EXISTS(SELECT 1 FROM users WHERE id = :id AND status = 'ACTIVE' AND deleted_at IS NULL)
                """).param("id", session.userId()).query(Boolean.class).single();
        if (!active) return Optional.empty();

        String next = newToken();
        String nextHash = hash(next);
        db.sql("UPDATE refresh_sessions SET current_token_hash = :hash WHERE id = :id")
                .param("hash", nextHash).param("id", sessionId).update();
        remember(sessionId, nextHash);
        return Optional.of(new Renewal(accessTokens.issue(session.userId()),
                new Grant(sessionId, next, session.expiresAt())));
    }

    @Transactional
    public boolean logout(UUID sessionId, String token) {
        if (sessionId == null || !hasToken(token)) return false;
        return lockByToken(hash(token)).filter(session -> session.id().equals(sessionId)).map(session -> {
            revoke(sessionId);
            return true;
        }).orElse(false);
    }

    private Optional<StoredSession> lockByToken(String hash) {
        return db.sql("""
                SELECT id, user_id, current_token_hash, expires_at, revoked_at IS NOT NULL AS revoked
                FROM refresh_sessions
                WHERE id = (SELECT session_id FROM refresh_session_tokens WHERE token_hash = :hash)
                FOR UPDATE
                """).param("hash", hash).query((row, index) -> new StoredSession(
                row.getObject("id", UUID.class), row.getObject("user_id", UUID.class),
                row.getString("current_token_hash"), row.getObject("expires_at", OffsetDateTime.class),
                row.getBoolean("revoked"))).optional();
    }

    private void revoke(UUID id) {
        db.sql("UPDATE refresh_sessions SET revoked_at = CURRENT_TIMESTAMP WHERE id = :id AND revoked_at IS NULL")
                .param("id", id).update();
    }

    private void remember(UUID id, String hash) {
        db.sql("INSERT INTO refresh_session_tokens (token_hash, session_id) VALUES (:hash, :id)")
                .param("hash", hash).param("id", id).update();
    }

    private static boolean hasToken(String token) {
        return token != null && token.length() == 43;
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    record Grant(UUID id, String token, OffsetDateTime expiresAt) {}
    record Renewal(String accessToken, Grant grant) {}
    private record StoredSession(UUID id, UUID userId, String currentHash, OffsetDateTime expiresAt, boolean revoked) {}
}
