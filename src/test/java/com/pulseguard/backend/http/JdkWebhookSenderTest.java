package com.pulseguard.backend.http;

import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.delivery.DeliveryOutcome;
import com.pulseguard.backend.entity.Endpoint;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Runs the sender against a real local HTTP server (the JDK's built-in one), so no extra libraries are needed. */
class JdkWebhookSenderTest {

    private HttpServer server;
    private JdkWebhookSender sender;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        sender = new JdkWebhookSender(client, Duration.ofMillis(500));
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private Endpoint start(String path) {
        server.start();
        Endpoint endpoint = new Endpoint();
        endpoint.setUrl("http://localhost:" + server.getAddress().getPort() + path);
        return endpoint;
    }

    private DeliveryMessage message() {
        return DeliveryMessage.firstAttempt(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "payment.succeeded", "{\"amount\":10}", Instant.now());
    }

    @Test
    void postsPayloadAsJsonAndReportsSuccess() {
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<String> contentType = new AtomicReference<>();
        server.createContext("/hook", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });

        DeliveryOutcome outcome = sender.send(message(), start("/hook"));

        assertThat(outcome).isInstanceOf(DeliveryOutcome.Success.class);
        assertThat(body.get()).isEqualTo("{\"amount\":10}");
        assertThat(contentType.get()).isEqualTo("application/json");
    }

    @Test
    void serverErrorIsRetryableAndCarriesRetryAfter() {
        server.createContext("/hook", exchange -> {
            exchange.getResponseHeaders().add("Retry-After", "7");
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });

        DeliveryOutcome outcome = sender.send(message(), start("/hook"));

        assertThat(outcome).isInstanceOfSatisfying(DeliveryOutcome.Retryable.class, r -> {
            assertThat(r.status()).isEqualTo(503);
            assertThat(r.retryAfterHint()).isEqualTo(Duration.ofSeconds(7));
        });
    }

    @Test
    void redirectIsNotFollowedAndIsPermanent() {
        server.createContext("/hook", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://localhost:1/elsewhere");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        DeliveryOutcome outcome = sender.send(message(), start("/hook"));

        assertThat(outcome).isInstanceOfSatisfying(DeliveryOutcome.Permanent.class,
                p -> assertThat(p.status()).isEqualTo(302));
    }

    @Test
    void slowReceiverTimesOutAsRetryable() {
        server.createContext("/hook", exchange -> {
            try {
                Thread.sleep(2000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });

        DeliveryOutcome outcome = sender.send(message(), start("/hook"));

        assertThat(outcome).isInstanceOfSatisfying(DeliveryOutcome.Retryable.class,
                r -> assertThat(r.status()).isNull());
    }

    @Test
    void invalidUrlIsPermanent() {
        Endpoint endpoint = new Endpoint();
        endpoint.setUrl("not a url");

        assertThat(sender.send(message(), endpoint)).isInstanceOf(DeliveryOutcome.Permanent.class);
    }
}
