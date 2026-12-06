package com.pulseguard.backend.service;

import com.pulseguard.backend.port.AlertNotifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Writes the alert to the log. Nothing is sent to anybody yet: a real channel (email through SMTP, Slack, a webhook)
 * replaces this class. A webhook channel must pass through the SSRF guard like every other outgoing call.
 */
@Component
public class LoggingAlertNotifier implements AlertNotifier {

    private static final Logger log = LoggerFactory.getLogger(LoggingAlertNotifier.class);

    @Override
    public void notify(Alert alert) {
        log.warn("ALERT {} tenant={} endpoint={} delivery={} to={}: {}",
                alert.kind(), alert.tenantId(), alert.endpointId(), alert.deliveryId(), alert.email(), alert.message());
    }
}
