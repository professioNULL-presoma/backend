package com.professionull.presoma.auth;

import com.professionull.presoma.api.Envelope;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("postgres")
@RequestMapping("/api")
public class AuthController {
    private static final String REFRESH_COOKIE = "jipsa_refresh";
    private final AuthService auth;
    private final RefreshSessions refreshSessions;

    public AuthController(AuthService auth, RefreshSessions refreshSessions) {
        this.auth = auth;
        this.refreshSessions = refreshSessions;
    }

    @PostMapping("/auth/signup")
    @ResponseStatus(HttpStatus.CREATED)
    public Envelope<SignupResult> signup(@RequestBody SignupRequest request) {
        return Envelope.ok(new SignupResult(auth.signup(request).id()));
    }

    @PostMapping("/auth/login")
    public Envelope<LoginResult> login(@RequestBody LoginRequest request) {
        return Envelope.ok(auth.login(request));
    }

    @PostMapping("/v1/users")
    @ResponseStatus(HttpStatus.CREATED)
    public Envelope<CreatedUser> createUser(@RequestBody CreateUser request) {
        return Envelope.ok(auth.signup(new SignupRequest(request.email(), request.password(),
                request.nickname(), request.consentDocumentIds())));
    }

    @PostMapping("/v1/sessions")
    @ResponseStatus(HttpStatus.CREATED)
    public Envelope<Session> createSession(@RequestBody LoginRequest request,
            @CookieValue(name = REFRESH_COOKIE, required = false) String previousToken,
            HttpServletResponse response) {
        LoginResult result = auth.login(request);
        SessionUser user = new SessionUser(result.user().id(), request.email().strip().toLowerCase(java.util.Locale.ROOT),
                result.user().nickname());
        var grant = refreshSessions.create(user.id(), previousToken);
        setRefreshCookie(response, grant.token(), Duration.between(Instant.now(), grant.expiresAt().toInstant()));
        return Envelope.ok(new Session(result.accessToken(), "Bearer", JwtAccessTokens.LIFETIME.toSeconds(),
                user, grant.id()));
    }

    @PostMapping(value = "/v1/sessions/refresh", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Envelope<AccessToken> refresh(@RequestBody SessionRequest request,
            @CookieValue(name = REFRESH_COOKIE, required = false) String token,
            HttpServletResponse response) {
        var renewal = refreshSessions.refresh(request.sessionId(), token).orElseThrow(AuthException::invalidToken);
        var grant = renewal.grant();
        setRefreshCookie(response, grant.token(), Duration.between(Instant.now(), grant.expiresAt().toInstant()));
        return Envelope.ok(new AccessToken(renewal.accessToken(), "Bearer", JwtAccessTokens.LIFETIME.toSeconds()));
    }

    @PostMapping(value = "/v1/sessions/logout", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(@RequestBody SessionRequest request,
            @CookieValue(name = REFRESH_COOKIE, required = false) String token,
            HttpServletResponse response) {
        if (refreshSessions.logout(request.sessionId(), token)) {
            setRefreshCookie(response, "", Duration.ZERO);
        }
    }

    @DeleteMapping(value = "/v1/users/me", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void withdraw(@RequestBody WithdrawRequest request,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            HttpServletResponse response) {
        auth.withdraw(authorization, request.password());
        setRefreshCookie(response, "", Duration.ZERO);
    }

    private static void setRefreshCookie(HttpServletResponse response, String token, Duration maxAge) {
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(REFRESH_COOKIE, token)
                .path("/api/v1/sessions").httpOnly(true).secure(true).sameSite("Strict")
                .maxAge(maxAge.isNegative() ? Duration.ZERO : maxAge).build().toString());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @GetMapping("/v1/users/{userId}")
    public Envelope<Member> getUser(@PathVariable("userId") UUID userId,
                                    @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false)
                                    String authorization) {
        Member member = auth.currentMember(authorization);
        if (!member.id().equals(userId)) {
            throw new AuthException(HttpStatus.FORBIDDEN, "FORBIDDEN", "본인의 회원 정보만 조회할 수 있어요.");
        }
        return Envelope.ok(member);
    }

    @GetMapping("/auth/me")
    public Envelope<Member> me(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false)
                               String authorization) {
        return Envelope.ok(auth.currentMember(authorization));
    }

    @GetMapping("/v1/consent-documents")
    public Envelope<ConsentDocuments> consentDocuments(@RequestParam("scope") String scope,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        return Envelope.ok(new ConsentDocuments(auth.consentDocuments(scope, authorization)));
    }

    @GetMapping("/consent-documents/{type}")
    public Envelope<ConsentDocument> consentDocument(@PathVariable("type") String type,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        return Envelope.ok(auth.consentDocument(type, authorization));
    }

    public record ConsentDocuments(List<ConsentDocument> items) {}
    public record SignupRequest(String email, String password, String nickname, List<UUID> agreedConsentDocumentIds) {}
    public record CreateUser(String email, String password, String nickname, List<UUID> consentDocumentIds) {}
    public record CreatedUser(UUID id, String email, String nickname, OffsetDateTime createdAt) {}
    public record SessionUser(UUID id, String email, String nickname) {}
    public record Session(String accessToken, String tokenType, long expiresIn, SessionUser user, UUID sessionId) {}
    public record SessionRequest(UUID sessionId) {}
    public record AccessToken(String accessToken, String tokenType, long expiresIn) {}
    public record LoginRequest(String email, String password) {}
    public record WithdrawRequest(String password) {}
    public record SignupResult(UUID userId) {}
    public record Member(UUID id, String nickname) {}
    public record LoginResult(String accessToken, Member user) {}
    public record ConsentDocument(UUID id, String documentType, String version, String title,
                                  String content, boolean isRequired, OffsetDateTime effectiveAt) {}
}
