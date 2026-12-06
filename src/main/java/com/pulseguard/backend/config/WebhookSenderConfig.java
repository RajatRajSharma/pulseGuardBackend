package com.pulseguard.backend.config;

import com.pulseguard.backend.http.GuardedWebhookSender;
import com.pulseguard.backend.http.JdkWebhookSender;
import com.pulseguard.backend.http.SsrfGuard;
import com.pulseguard.backend.http.SigningWebhookSender;
import com.pulseguard.backend.port.WebhookSender;
import com.pulseguard.backend.security.HmacSigner;
import com.pulseguard.backend.security.SecretCipher;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;

@Configuration
public class WebhookSenderConfig {

    @Bean
    HttpClient webhookHttpClient(@Value("${pulseguard.delivery.connect-timeout:3s}") Duration connectTimeout) {
        return HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)   // a redirect could lead to an internal address (SSRF)
                .version(HttpClient.Version.HTTP_1_1)         // plain HTTP/1.1 avoids the h2c upgrade attempt on http:// URLs
                .build();
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /** The sender the rest of the app uses: signing wraps the plain HTTP sender. */
    @Bean
    WebhookSender webhookSender(HttpClient webhookHttpClient,
                                @Value("${pulseguard.delivery.request-timeout:5s}") Duration requestTimeout,
                                SecretCipher secretCipher,
                                SsrfGuard ssrfGuard,
                                Clock clock) {
        WebhookSender http = new JdkWebhookSender(webhookHttpClient, requestTimeout);
        WebhookSender signing = new SigningWebhookSender(http, new HmacSigner(), secretCipher, clock);
        // Outermost: a blocked target is refused before its secret is decrypted or anything is sent.
        return new GuardedWebhookSender(signing, ssrfGuard);
    }

    @Bean
    SsrfGuard ssrfGuard(@Value("${pulseguard.delivery.allow-private-targets:false}") boolean allowPrivateTargets) {
        return new SsrfGuard(allowPrivateTargets);
    }
}
