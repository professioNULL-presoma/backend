package com.professionull.presoma.contracts;

import com.fasterxml.jackson.annotation.JsonAlias;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import com.professionull.presoma.auth.AuthService;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("postgres")
@RequestMapping("/api/v1/checks")
class CheckController {
    private final AuthService auth;
    private final CheckService checks;

    CheckController(AuthService auth, CheckService checks) {
        this.auth = auth;
        this.checks = checks;
    }

    // Long으로 변환한 뒤에는 -0.5와 확인된 0원을 구별할 수 없다.
    static final class WonDeserializer extends ValueDeserializer<Long> {
        @Override
        public Long deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
                return context.reportInputMismatch(Long.class, "금액은 원 단위 정수여야 합니다.");
            }
            return parser.getLongValue();
        }
    }

    record Input(UUID uploadId, String address,
                 @JsonDeserialize(using = WonDeserializer.class) Long deposit,
                 @JsonDeserialize(using = WonDeserializer.class) Long monthlyRent,
                 LocalDate contractDate, Map<String, Boolean> userChecks,
                 @JsonAlias("other_deposits")
                 @JsonDeserialize(using = WonDeserializer.class) Long otherDeposits) {}

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public CheckService.Receipt submit(@RequestHeader(value="Authorization", required=false) String token,
                                       @RequestBody Input request) {
        return checks.submit(auth.currentMember(token).id(), request);
    }

    @GetMapping("/{id}")
    public CheckService.Detail get(@RequestHeader(value="Authorization", required=false) String token,
                                   @PathVariable("id") UUID id,
                                   HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        return checks.get(auth.currentMember(token).id(), id);
    }

    @GetMapping
    public CheckService.History history(@RequestHeader(value="Authorization", required=false) String token,
                                        @RequestParam(value="page", defaultValue="0") int page,
                                        @RequestParam(value="size", defaultValue="20") int size,
                                        HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        return checks.history(auth.currentMember(token).id(), page, size);
    }
}
