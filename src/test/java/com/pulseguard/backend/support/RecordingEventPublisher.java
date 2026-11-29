package com.pulseguard.backend.support;

import com.pulseguard.backend.delivery.DeliveryMessage;
import com.pulseguard.backend.port.EventPublisher;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

/** Stands in for Kafka in API tests: remembers what was published and can be told to fail. */
public class RecordingEventPublisher implements EventPublisher {

    private final List<DeliveryMessage> published = new CopyOnWriteArrayList<>();
    private volatile boolean failing;

    @Override
    public CompletableFuture<Void> publish(DeliveryMessage message) {
        if (failing) {
            return CompletableFuture.failedFuture(new IllegalStateException("broker is down"));
        }
        published.add(message);
        return CompletableFuture.completedFuture(null);
    }

    public List<DeliveryMessage> messages() {
        return List.copyOf(published);
    }

    public void failFromNowOn(boolean failing) {
        this.failing = failing;
    }

    public void reset() {
        published.clear();
        failing = false;
    }
}
