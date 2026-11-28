package com.pulseguard.backend.config;

import com.pulseguard.backend.repository.ApiKeyRepository;
import com.pulseguard.backend.security.ApiKeyAuthFilter;
import com.pulseguard.backend.security.ProblemDetailSecurityHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;

@Configuration
public class SecurityConfig {

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http, ApiKeyRepository apiKeyRepository) throws Exception {
        ProblemDetailSecurityHandler problems = new ProblemDetailSecurityHandler();

        http
            .csrf(csrf -> csrf.disable())   // CSRF is for browser cookies; our API has none
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))   // no sessions, every request carries its key
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/actuator/health", "/error").permitAll()
                .requestMatchers("/api/v1/api-keys/**").hasRole("ADMIN")   // TEMP: admin login until JWT dashboard login (Week 5)
                .requestMatchers("/api/v1/**").hasRole("API_CLIENT")        // everything else needs a valid API key
                .anyRequest().denyAll())
            .addFilterBefore(new ApiKeyAuthFilter(apiKeyRepository), BasicAuthenticationFilter.class)
            .httpBasic(basic -> basic.authenticationEntryPoint(problems))
            .exceptionHandling(e -> e.authenticationEntryPoint(problems).accessDeniedHandler(problems));

        return http.build();
    }
}
