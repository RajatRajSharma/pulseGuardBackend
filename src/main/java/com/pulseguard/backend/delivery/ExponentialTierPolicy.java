package com.pulseguard.backend.delivery;

import com.pulseguard.backend.config.KafkaTopicConfig;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.DoubleSupplier;

/**
 * Waits longer after each failure: 5 seconds, 1 minute, 10 minutes, then 1 hour.
 * Each wait has its own retry topic, so a long wait never holds up a short one.
 *
 * The delay is spread randomly by plus or minus 20%, so many deliveries that failed together (for example
 * because one receiver was down) do not all come back at the same second.
 * If the receiver sent {@code Retry-After}, the longer of the two delays is used.
 */
public class ExponentialTierPolicy implements RetryPolicy {

    private record Tier(String topic, Duration delay) {}

    private static final List<Tier> TIERS = List.of(
            new Tier(KafkaTopicConfig.RETRY_5S, Duration.ofSeconds(5)),
            new Tier(KafkaTopicConfig.RETRY_1M, Duration.ofMinutes(1)),
            new Tier(KafkaTopicConfig.RETRY_10M, Duration.ofMinutes(10)),
            new Tier(KafkaTopicConfig.RETRY_1H, Duration.ofHours(1)));

    private static final double JITTER = 0.2;

    private final Clock clock;
    private final int maxAttempts;
    private final DoubleSupplier random;   // a number from 0 (included) to 1 (excluded)

    public ExponentialTierPolicy(Clock clock, int maxAttempts, DoubleSupplier random) {
        this.clock = clock;
        this.maxAttempts = maxAttempts;
        this.random = random;
    }

    @Override
    public RetryDecision defer() {
        // One minute is the breaker's first cooldown. A longer cooldown just means the message comes back and is parked again.
        Tier tier = TIERS.get(1);
        return new RetryDecision(tier.topic(), clock.instant().plus(jitter(tier.delay())));
    }

    private Duration jitter(Duration wait) {
        double factor = 1 - JITTER + 2 * JITTER * random.getAsDouble();   // 0.8 to 1.2
        return Duration.ofMillis(Math.round(wait.toMillis() * factor));
    }

    @Override
    public Optional<RetryDecision> next(int attemptJustFailed, DeliveryOutcome.Retryable cause) {
        if (attemptJustFailed >= maxAttempts) {
            return Optional.empty();
        }
        // After the last tier, every further retry uses it again.
        Tier tier = TIERS.get(Math.min(attemptJustFailed, TIERS.size()) - 1);

        Duration wait = tier.delay();
        if (cause.retryAfterHint() != null && cause.retryAfterHint().compareTo(wait) > 0) {
            wait = cause.retryAfterHint();
        }
        return Optional.of(new RetryDecision(tier.topic(), clock.instant().plus(jitter(wait))));
    }
}
