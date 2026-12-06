package com.pulseguard.backend.delivery;

import com.pulseguard.backend.config.KafkaTopicConfig;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class ExponentialTierPolicyTest {

    private static final Instant NOW = Instant.parse("2026-12-06T10:00:00Z");
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    private static final DeliveryOutcome.Retryable FAILED = new DeliveryOutcome.Retryable(503, "http 503", null);

    /** Random value 0.5 gives factor 1.0, so the delay is exactly the tier's delay. */
    private ExponentialTierPolicy policy(int maxAttempts, double random) {
        return new ExponentialTierPolicy(clock, maxAttempts, () -> random);
    }

    @Test
    void eachFailureMovesToTheNextTier() {
        ExponentialTierPolicy policy = policy(5, 0.5);

        assertThat(policy.next(1, FAILED)).contains(new RetryDecision(KafkaTopicConfig.RETRY_5S, NOW.plusSeconds(5)));
        assertThat(policy.next(2, FAILED)).contains(new RetryDecision(KafkaTopicConfig.RETRY_1M, NOW.plusSeconds(60)));
        assertThat(policy.next(3, FAILED)).contains(new RetryDecision(KafkaTopicConfig.RETRY_10M, NOW.plusSeconds(600)));
        assertThat(policy.next(4, FAILED)).contains(new RetryDecision(KafkaTopicConfig.RETRY_1H, NOW.plusSeconds(3600)));
    }

    @Test
    void stopsWhenAttemptsAreUsedUp() {
        ExponentialTierPolicy policy = policy(5, 0.5);

        assertThat(policy.next(5, FAILED)).isEmpty();
        assertThat(policy.next(6, FAILED)).isEmpty();
    }

    @Test
    void maxAttemptsOfOneMeansNoRetry() {
        assertThat(policy(1, 0.5).next(1, FAILED)).isEmpty();
    }

    @Test
    void jitterSpreadsTheDelayByTwentyPercentEachWay() {
        Optional<RetryDecision> shortest = policy(5, 0.0).next(2, FAILED);   // factor 0.8
        Optional<RetryDecision> longest = policy(5, 0.999999).next(2, FAILED);   // factor just under 1.2

        assertThat(shortest.orElseThrow().notBefore()).isEqualTo(NOW.plusMillis(48_000));
        assertThat(longest.orElseThrow().notBefore()).isBetween(NOW.plusMillis(71_900), NOW.plusMillis(72_000));
    }

    @Test
    void aLongerRetryAfterFromTheReceiverWins() {
        DeliveryOutcome.Retryable asked = new DeliveryOutcome.Retryable(429, "rate limited", Duration.ofSeconds(30));

        RetryDecision decision = policy(5, 0.5).next(1, asked).orElseThrow();

        assertThat(decision.topic()).isEqualTo(KafkaTopicConfig.RETRY_5S);   // still the tier of this attempt
        assertThat(decision.notBefore()).isEqualTo(NOW.plusSeconds(30));
    }

    @Test
    void aShorterRetryAfterIsIgnored() {
        DeliveryOutcome.Retryable asked = new DeliveryOutcome.Retryable(429, "rate limited", Duration.ofSeconds(1));

        assertThat(policy(5, 0.5).next(2, asked).orElseThrow().notBefore()).isEqualTo(NOW.plusSeconds(60));
    }

    @Test
    void deferParksTheMessageOnTheOneMinuteTopicWithJitter() {
        assertThat(policy(5, 0.5).defer()).isEqualTo(new RetryDecision(KafkaTopicConfig.RETRY_1M, NOW.plusSeconds(60)));
        assertThat(policy(5, 0.0).defer().notBefore()).isEqualTo(NOW.plusMillis(48_000));
    }

    @Test
    void afterTheLastTierTheLastTierIsReused() {
        ExponentialTierPolicy policy = policy(10, 0.5);

        assertThat(policy.next(8, FAILED).orElseThrow().topic()).isEqualTo(KafkaTopicConfig.RETRY_1H);
    }
}
