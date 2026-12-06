package com.pulseguard.backend.http;

import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.delivery.DeliveryOutcome;
import com.pulseguard.backend.delivery.ErrorClassifier;
import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.port.WebhookSender;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/** Sends webhooks with the JDK {@link HttpClient}. */
public class JdkWebhookSender implements WebhookSender {

    private final HttpClient client;
    private final Duration requestTimeout;

    /**
     * @param client         should be built with {@code followRedirects(NEVER)}: a redirect could point at an internal address
     * @param requestTimeout limit for the whole exchange, from sending the request to receiving the response headers
     */
    public JdkWebhookSender(HttpClient client, Duration requestTimeout) {
        this.client = client;
        this.requestTimeout = requestTimeout;
    }

    @Override
    public DeliveryOutcome send(DeliveryMessage message, Endpoint endpoint, Map<String, String> extraHeaders) {
        long start = System.nanoTime();
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(endpoint.getUrl()))
                    .timeout(requestTimeout)
                    .header("Content-Type", "application/json")
                    .header("User-Agent", "PulseGuard/1.0")
                    .header("X-PulseGuard-Event-Id", message.eventId().toString())
                    .header("X-PulseGuard-Delivery-Id", message.deliveryId().toString())
                    .header("X-PulseGuard-Event-Type", message.eventType())
                    .header("X-PulseGuard-Attempt", String.valueOf(message.attempt()))
                    .POST(HttpRequest.BodyPublishers.ofString(message.payloadJson()));
            extraHeaders.forEach(builder::header);
            HttpRequest request = builder.build();
            // The body is never read, so drop it; only the status and headers matter.
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            long latencyMs = Duration.ofNanos(System.nanoTime() - start).toMillis();
            return ErrorClassifier.fromStatus(response.statusCode(), latencyMs,
                    response.headers().firstValue("Retry-After").orElse(null));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();   // keep the interrupt flag so the caller can stop
            return ErrorClassifier.fromException(new java.io.IOException("interrupted", e));
        } catch (Exception e) {
            return ErrorClassifier.fromException(e);
        }
    }
}
