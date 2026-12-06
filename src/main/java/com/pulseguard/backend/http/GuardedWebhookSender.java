package com.pulseguard.backend.http;

import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.delivery.DeliveryOutcome;
import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.port.WebhookSender;

import java.net.URI;
import java.util.Map;

/**
 * Checks the target with {@link SsrfGuard} before anything is sent or signed.
 * A blocked target is a permanent failure: the same URL will be blocked again, so retrying cannot help.
 *
 * Known limit: the guard resolves the name, then the HTTP client resolves it again to connect. A hostile DNS server
 * could answer differently the second time (DNS rebinding). The JVM caches a successful lookup for 30 seconds
 * (networkaddress.cache.ttl), so the second lookup normally returns the address that was checked.
 * Removing the gap completely needs a custom resolver for the HTTP client.
 */
public class GuardedWebhookSender implements WebhookSender {

    private final WebhookSender delegate;
    private final SsrfGuard guard;

    public GuardedWebhookSender(WebhookSender delegate, SsrfGuard guard) {
        this.delegate = delegate;
        this.guard = guard;
    }

    @Override
    public DeliveryOutcome send(DeliveryMessage message, Endpoint endpoint, Map<String, String> extraHeaders) {
        try {
            guard.assertSafe(URI.create(endpoint.getUrl()));
        } catch (SsrfGuard.BlockedTargetException e) {
            return new DeliveryOutcome.Permanent(0, "blocked: " + e.getMessage());
        } catch (IllegalArgumentException e) {
            return new DeliveryOutcome.Permanent(0, "invalid url");
        }
        return delegate.send(message, endpoint, extraHeaders);
    }
}
