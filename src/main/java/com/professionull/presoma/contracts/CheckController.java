package com.professionull.presoma.contracts;

import com.professionull.presoma.auth.AuthService;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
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

    record Input(UUID uploadId, String address, Long deposit, Long monthlyRent,
                 LocalDate contractDate, Map<String, Boolean> userChecks, Long otherDeposits) {}

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public CheckService.Receipt submit(@RequestHeader(value="Authorization", required=false) String token,
                                       @RequestBody Input request) {
        return checks.submit(auth.currentMember(token).id(), request);
    }

    @GetMapping("/{id}")
    public CheckService.Detail get(@RequestHeader(value="Authorization", required=false) String token,
                                   @PathVariable("id") UUID id) {
        return checks.get(auth.currentMember(token).id(), id);
    }

    @GetMapping
    public CheckService.History history(@RequestHeader(value="Authorization", required=false) String token,
                                        @RequestParam(value="page", defaultValue="0") int page,
                                        @RequestParam(value="size", defaultValue="20") int size) {
        return checks.history(auth.currentMember(token).id(), page, size);
    }
}
