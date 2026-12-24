package com.professionull.presoma.auth;

import com.professionull.presoma.auth.AuthController.ConsentDocument;
import com.professionull.presoma.auth.AuthController.LoginRequest;
import com.professionull.presoma.auth.AuthController.LoginResult;
import com.professionull.presoma.auth.AuthController.Member;
import com.professionull.presoma.auth.AuthController.SignupRequest;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("postgres")
public class AuthService {
    private static final String SIGNUP_PRIVACY = "SIGNUP_PRIVACY";
    private static final List<String> CONTRACT_TYPES = List.of("CONTRACT_PROCESSING", "EXPERT_SHARING", "RESEARCH_USE");
    private static final Pattern EMAIL = Pattern.compile("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");
    private static final Pattern LETTER = Pattern.compile("[A-Za-z]");
    private static final Pattern DIGIT = Pattern.compile("[0-9]");
    private static final int MAX_PASSWORD_BYTES = 72;

    private final JdbcClient db;
    private final JwtAccessTokens tokens;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();
    private final String missingUserHash = passwords.encode(UUID.randomUUID().toString());

    AuthService(JdbcClient db, JwtAccessTokens tokens) {
        this.db = db;
        this.tokens = tokens;
    }

    @Transactional
    public AuthController.CreatedUser signup(SignupRequest request) {
        String email = normalizeEmail(request.email());
        String nickname = request.nickname() == null ? "" : request.nickname().strip();
        String password = request.password();
        int nicknameLength = nickname.codePointCount(0, nickname.length());
        if (nicknameLength < 2 || nicknameLength > 20) {
            throw AuthException.invalidInput("nickname");
        }
        if (!validSignupPassword(password)) {
            throw AuthException.invalidInput("password");
        }
        ConsentDocument document = latestDocument(SIGNUP_PRIVACY);
        if (!List.of(document.id()).equals(request.agreedConsentDocumentIds())) {
            throw new AuthException(HttpStatus.BAD_REQUEST, "INVALID_CONSENT",
                    "현재 시행 중인 가입 동의 문서를 확인해 주세요.");
        }

        AuthController.CreatedUser user = db.sql("""
                INSERT INTO users (email, password_hash, nickname) VALUES (:email, :password, :nickname)
                ON CONFLICT (email) DO NOTHING RETURNING id, email, nickname, created_at
                """)
                .param("email", email)
                .param("password", passwords.encode(password))
                .param("nickname", nickname)
                .query((row, index) -> new AuthController.CreatedUser(row.getObject("id", UUID.class),
                        row.getString("email"), row.getString("nickname"), row.getObject("created_at", OffsetDateTime.class)))
                .optional()
                .orElseThrow(() -> new AuthException(HttpStatus.CONFLICT, "EMAIL_ALREADY_EXISTS", "이미 가입된 이메일이에요."));

        db.sql("""
                INSERT INTO user_consents (user_id, consent_document_id, consent_status, agreed_at)
                VALUES (:userId, :documentId, 'AGREED', CURRENT_TIMESTAMP)
                """)
                .param("userId", user.id())
                .param("documentId", document.id())
                .update();
        return user;
    }

    @Transactional
    public LoginResult login(LoginRequest request) {
        String email = normalizeEmail(request.email());
        if (request.password() == null || request.password().isEmpty()) {
            throw AuthException.invalidInput("password");
        }
        if (!validPasswordLength(request.password())) {
            throw AuthException.invalidCredentials();
        }
        Account account = db.sql("""
                SELECT id, nickname, password_hash FROM users
                WHERE email = :email AND status = 'ACTIVE' AND deleted_at IS NULL
                """)
                .param("email", email)
                .query((row, index) -> new Account(
                        row.getObject("id", UUID.class), row.getString("nickname"), row.getString("password_hash")))
                .optional().orElse(null);

        String hash = account == null ? missingUserHash : account.passwordHash();
        if (!passwords.matches(request.password(), hash) || account == null) {
            throw AuthException.invalidCredentials();
        }
        int updated = db.sql("""
                UPDATE users SET last_login_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                WHERE id = :id AND status = 'ACTIVE' AND deleted_at IS NULL
                """)
                .param("id", account.id()).update();
        if (updated != 1) {
            throw AuthException.invalidCredentials();
        }
        return new LoginResult(tokens.issue(account.id()), new Member(account.id(), account.nickname()));
    }

    /**
     * 비밀번호로 본인을 다시 확인한 뒤 탈퇴한다. 체크리스트 기록(접수 주소·결과)과 로그인 세션을 지우고
     * 계정 정보를 비식별화한다. 같은 이메일로 다시 가입할 수 있다.
     */
    @Transactional
    public void withdraw(String authorization, String password) {
        UUID userId = currentMember(authorization).id();
        if (!validPasswordLength(password)) {
            throw AuthException.invalidCredentials();
        }
        String hash = db.sql("SELECT password_hash FROM users WHERE id = :id AND status = 'ACTIVE' AND deleted_at IS NULL")
                .param("id", userId).query(String.class).optional().orElseThrow(AuthException::invalidToken);
        if (!passwords.matches(password, hash)) {
            throw AuthException.invalidCredentials();
        }
        db.sql("DELETE FROM registry_checks WHERE user_id = :id").param("id", userId).update();
        db.sql("DELETE FROM refresh_sessions WHERE user_id = :id").param("id", userId).update();
        int updated = db.sql("""
                UPDATE users SET status = 'WITHDRAWN', withdrawn_at = CURRENT_TIMESTAMP, deleted_at = CURRENT_TIMESTAMP,
                    updated_at = CURRENT_TIMESTAMP, email = :email, nickname = '탈퇴한 회원', password_hash = :hash
                WHERE id = :id AND status = 'ACTIVE' AND deleted_at IS NULL
                """)
                .param("email", "withdrawn-" + userId + "@withdrawn.invalid")
                .param("hash", passwords.encode(UUID.randomUUID().toString()))
                .param("id", userId).update();
        if (updated != 1) {
            throw AuthException.invalidToken();
        }
    }

    public Member currentMember(String authorization) {
        UUID userId = tokens.requireUserId(authorization);
        return db.sql("SELECT id, nickname FROM users WHERE id = :id AND status = 'ACTIVE' AND deleted_at IS NULL")
                .param("id", userId)
                .query((row, index) -> new Member(row.getObject("id", UUID.class), row.getString("nickname")))
                .optional().orElseThrow(AuthException::invalidToken);
    }

    public List<ConsentDocument> consentDocuments(String scope, String authorization) {
        return switch (scope.toLowerCase(Locale.ROOT)) {
            case "signup" -> currentDocuments(List.of(SIGNUP_PRIVACY));
            case "contract" -> {
                currentMember(authorization);
                yield currentDocuments(CONTRACT_TYPES);
            }
            default -> throw AuthException.invalidInput("scope");
        };
    }

    public ConsentDocument consentDocument(String type, String authorization) {
        String documentType = type.toUpperCase(Locale.ROOT).replace('-', '_');
        if (!SIGNUP_PRIVACY.equals(documentType)) {
            if (!CONTRACT_TYPES.contains(documentType)) {
                throw AuthException.invalidInput("type");
            }
            currentMember(authorization);
        }
        return latestDocument(documentType);
    }

    private ConsentDocument latestDocument(String type) {
        return currentDocuments(List.of(type)).stream().findFirst()
                .orElseThrow(() -> new AuthException(HttpStatus.NOT_FOUND, "CONSENT_DOCUMENT_NOT_FOUND",
                        "현재 시행 중인 동의 문서가 없어요."));
    }

    private List<ConsentDocument> currentDocuments(List<String> types) {
        return db.sql("""
                SELECT DISTINCT ON (document_type) id, document_type, version, title, content, is_required,
                    effective_at, created_at
                FROM consent_documents
                WHERE document_type IN (:types) AND status = 'ACTIVE'
                  AND deleted_at IS NULL AND effective_at <= CURRENT_TIMESTAMP
                ORDER BY document_type, effective_at DESC, created_at DESC, id DESC
                """)
                .param("types", types)
                .query((row, index) -> new ConsentDocument(row.getObject("id", UUID.class),
                        row.getString("document_type"), row.getString("version"), row.getString("title"),
                        row.getString("content"), row.getBoolean("is_required"),
                        row.getObject("effective_at", OffsetDateTime.class)))
                .list();
    }

    private static String normalizeEmail(String input) {
        String email = input == null ? "" : input.strip().toLowerCase(Locale.ROOT);
        if (email.length() > 255 || !EMAIL.matcher(email).matches()) {
            throw AuthException.invalidInput("email");
        }
        return email;
    }

    private static boolean validSignupPassword(String password) {
        return validPasswordLength(password) && password.length() >= 8
                && LETTER.matcher(password).find() && DIGIT.matcher(password).find();
    }

    private static boolean validPasswordLength(String password) {
        return password != null && !password.isEmpty() && password.length() <= MAX_PASSWORD_BYTES
                && password.getBytes(StandardCharsets.UTF_8).length <= MAX_PASSWORD_BYTES;
    }

    private record Account(UUID id, String nickname, String passwordHash) {}
}
