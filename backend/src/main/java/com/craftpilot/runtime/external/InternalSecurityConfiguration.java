package com.craftpilot.runtime.external;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Security chain for {@code /internal/**}. Port separation and the service credential are enforced earlier by
 * {@link InternalEndpointFilter}, and every run-scoped call is checked against its run token; this chain only keeps
 * the merchant-user machinery (sessions, CSRF, Basic auth) away from worker calls. Ordered before the main chain,
 * which still denies everything outside {@code /api/v1/**} and the health probes.
 */
@Configuration
public class InternalSecurityConfiguration {
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    SecurityFilterChain internalSecurity(HttpSecurity http) throws Exception {
        http.securityMatcher("/internal/**")
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable())
                .requestCache(cache -> cache.disable())
                .authorizeHttpRequests(rules -> rules.anyRequest().permitAll());
        return http.build();
    }
}
