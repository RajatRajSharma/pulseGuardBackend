package com.pulseguard.backend.dev;

import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.concurrent.ThreadLocalRandom;

/**
 * A fake webhook receiver for trying out delivery by hand. It exists only with the {@code dev} profile
 * (run with {@code --spring.profiles.active=dev}), so it is never present in production.
 * Register an endpoint with a URL such as {@code http://localhost:8080/mock/fail500}.
 */
@Profile("dev")
@RestController
@RequestMapping("/mock")
public class MockReceiverController {

    /** Always answers 200. */
    @PostMapping("/ok")
    ResponseEntity<String> ok(@RequestBody(required = false) String body) {
        return ResponseEntity.ok("ok");
    }

    /** Always answers 500, to exercise retries. */
    @PostMapping("/fail500")
    ResponseEntity<String> fail500(@RequestBody(required = false) String body) {
        return ResponseEntity.internalServerError().body("boom");
    }

    /** Waits {@code delayMs} (default 10 s, longer than the request timeout) and then answers 200, to exercise timeouts. */
    @PostMapping("/slow")
    ResponseEntity<String> slow(@RequestParam(defaultValue = "10000") long delayMs,
                                @RequestBody(required = false) String body) throws InterruptedException {
        Thread.sleep(delayMs);
        return ResponseEntity.ok("slow ok");
    }

    /** Answers 500 for {@code failPercent} percent of calls (default 50) and 200 for the rest. */
    @PostMapping("/flaky")
    ResponseEntity<String> flaky(@RequestParam(defaultValue = "50") int failPercent,
                                 @RequestBody(required = false) String body) {
        if (ThreadLocalRandom.current().nextInt(100) < failPercent) {
            return ResponseEntity.internalServerError().body("flaky failure");
        }
        return ResponseEntity.ok("flaky ok");
    }
}
