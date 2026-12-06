package com.pulseguard.backend.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.pulseguard.backend.entity.AlertSettings;
import com.pulseguard.backend.port.AlertNotifier;
import com.pulseguard.backend.repository.AlertSettingsRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Decides whether a failure becomes an alert, and hands it to the notifier.
 *
 * Alert storm: an endpoint that is down can dead-letter thousands of deliveries in a minute. The first one raises an
 * alert; for the same tenant, kind and endpoint the next ones are dropped for the cooldown. The cooldown is kept in this
 * process, so with several workers each may send one alert per cooldown. A shared cooldown (Redis SET NX with a TTL)
 * is the next step if that becomes noisy.
 */
@Service
public class AlertService {

    private final AlertSettingsRepository settings;
    private final AlertNotifier notifier;
    private final Cache<String, Boolean> recentlyAlerted;

    public AlertService(AlertSettingsRepository settings, AlertNotifier notifier,
                        @Value("${pulseguard.alerts.cooldown:5m}") Duration cooldown) {
        this.settings = settings;
        this.notifier = notifier;
        this.recentlyAlerted = Caffeine.newBuilder().expireAfterWrite(cooldown).maximumSize(100_000).build();
    }

    public void deliveryDeadLettered(UUID tenantId, UUID endpointId, UUID deliveryId, String reason) {
        raise(AlertNotifier.Kind.DELIVERY_DEAD_LETTERED, tenantId, endpointId, deliveryId, AlertSettings::isOnDeadLetter,
                "A delivery failed for good and was moved to the dead-letter queue: " + reason);
    }

    public void endpointPaused(UUID tenantId, UUID endpointId) {
        raise(AlertNotifier.Kind.ENDPOINT_PAUSED, tenantId, endpointId, null, AlertSettings::isOnEndpointPaused,
                "The endpoint failed too many times in a row and was paused. New events are kept and sent when it recovers.");
    }

    private void raise(AlertNotifier.Kind kind, UUID tenantId, UUID endpointId, UUID deliveryId,
                       Predicate<AlertSettings> wantsThis, String message) {
        // Cheapest check first: in memory, so a burst of failures costs one database read per cooldown, not one each.
        String key = kind + ":" + tenantId + ":" + endpointId;
        if (recentlyAlerted.asMap().putIfAbsent(key, Boolean.TRUE) != null) {
            return;
        }
        Optional<AlertSettings> found = settings.findById(tenantId).filter(AlertSettings::isEnabled).filter(wantsThis);
        if (found.isEmpty() || found.get().getEmail() == null) {
            return;
        }
        notifier.notify(new AlertNotifier.Alert(kind, tenantId, endpointId, deliveryId, found.get().getEmail(), message));
    }
}
