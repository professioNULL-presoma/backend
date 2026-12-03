package com.professionull.presoma.auth;

import com.professionull.presoma.api.ApiException;
import com.professionull.presoma.api.Envelope.Detail;
import java.util.List;
import org.springframework.http.HttpStatus;

public final class AuthException extends ApiException {
    AuthException(HttpStatus status, String code, String message) {
        super(status, code, message);
    }

    private AuthException(String field) {
        super(HttpStatus.BAD_REQUEST, "INVALID_INPUT", "입력값을 확인해 주세요.",
                List.of(new Detail(field, "입력값을 확인해 주세요.")));
    }

    static AuthException invalidInput(String field) {
        return new AuthException(field);
    }

    static AuthException missingToken() {
        return new AuthException(HttpStatus.UNAUTHORIZED, "AUTHENTICATION_REQUIRED", "로그인해 주세요.");
    }

    static AuthException invalidCredentials() {
        return new AuthException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "이메일 또는 비밀번호가 맞지 않아요.");
    }

    static AuthException invalidToken() {
        return new AuthException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "다시 로그인해 주세요.");
    }

    static AuthException expiredToken() {
        return new AuthException(HttpStatus.UNAUTHORIZED, "TOKEN_EXPIRED", "다시 로그인해 주세요.");
    }
}
