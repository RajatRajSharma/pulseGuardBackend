package com.pulseguard.backend.delivery;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import javax.net.ssl.SSLException;
import java.net.ConnectException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class ErrorClassifierTest {

    @ParameterizedTest(name = "HTTP {0} -> {1}")
    @CsvSource({
            "200, Success",  "201, Success",  "204, Success",
            "408, Retryable", "429, Retryable", "500, Retryable", "502, Retryable", "503, Retryable", "504, Retryable",
            "301, Permanent", "302, Permanent", "307, Permanent",
            "400, Permanent", "401, Permanent", "403, Permanent", "404, Permanent", "410, Permanent", "422, Permanent"
    })
    void statusMapsToOutcomeType(int status, String expected) {
        DeliveryOutcome outcome = ErrorClassifier.fromStatus(status, 12, null);

        assertThat(outcome.getClass().getSimpleName()).isEqualTo(expected);
    }

    @Test
    void successKeepsStatusAndLatency() {
        assertThat(ErrorClassifier.fromStatus(200, 42, null)).isEqualTo(new DeliveryOutcome.Success(200, 42));
    }

    @ParameterizedTest(name = "Retry-After \"{0}\" -> {1} s")
    @CsvSource({"120, 120", "0, 0", "' 30 ', 30"})
    void retryAfterSecondsAreHonouredOn429(String header, long seconds) {
        DeliveryOutcome.Retryable outcome = (DeliveryOutcome.Retryable) ErrorClassifier.fromStatus(429, 5, header);

        assertThat(outcome.retryAfterHint()).isEqualTo(Duration.ofSeconds(seconds));
    }

    @ParameterizedTest(name = "Retry-After \"{0}\" is ignored")
    @CsvSource(value = {"Wed, 21 Oct 2026 07:28:00 GMT", "soon", "-5"}, delimiter = '|')
    void unusableRetryAfterGivesNoHint(String header) {
        DeliveryOutcome.Retryable outcome = (DeliveryOutcome.Retryable) ErrorClassifier.fromStatus(503, 5, header);

        assertThat(outcome.retryAfterHint()).isNull();
    }

    @Test
    void missingRetryAfterGivesNoHint() {
        DeliveryOutcome.Retryable outcome = (DeliveryOutcome.Retryable) ErrorClassifier.fromStatus(500, 5, null);

        assertThat(outcome.retryAfterHint()).isNull();
        assertThat(outcome.status()).isEqualTo(500);
    }

    @Test
    void networkErrorsAreRetryableWithoutStatus() {
        for (Throwable error : new Throwable[]{
                new HttpTimeoutException("timed out"), new ConnectException("refused"), new SSLException("handshake")}) {
            assertThat(ErrorClassifier.fromException(error))
                    .isInstanceOfSatisfying(DeliveryOutcome.Retryable.class, r -> assertThat(r.status()).isNull());
        }
    }

    @Test
    void invalidRequestIsPermanent() {
        assertThat(ErrorClassifier.fromException(new IllegalArgumentException("bad uri")))
                .isInstanceOfSatisfying(DeliveryOutcome.Permanent.class, p -> assertThat(p.status()).isZero());
    }

    @Test
    void unknownErrorIsRetryable() {
        assertThat(ErrorClassifier.fromException(new IllegalStateException("?")))
                .isInstanceOf(DeliveryOutcome.Retryable.class);
    }
}
