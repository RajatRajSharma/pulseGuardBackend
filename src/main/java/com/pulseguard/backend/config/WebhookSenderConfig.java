package com.pulseguard.backend.config;

import com.pulseguard.backend.http.JdkWebhookSender;
import com.pulseguard.backend.port.WebhookSender;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.http.HttpClient;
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
    WebhookSender webhookSender(HttpClient webhookHttpClient,
                                @Value("${pulseguard.delivery.request-timeout:5s}") Duration requestTimeout) {
        return new JdkWebhookSender(webhookHttpClient, requestTimeout);
    }
}
