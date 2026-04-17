// ─── ApiGatewayApplication.java ──────────────────────────────────────────────
package com.retailhub.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * API Gateway — Single entry point for all frontend → microservice calls.
 *
 * Responsibilities:
 * 1. JWT validation (Azure AD token) — done ONCE here, not per-service
 * 2. Route to correct microservice based on path prefix
 * 3. Load balancing between service replicas in AKS
 * 4. Rate limiting (optional — via Redis)
 *
 * WHY Spring Cloud Gateway over Nginx/Kong?
 * - Written in Java — same Spring Security ecosystem
 * - JWT claims extraction and forwarding via filter
 * - Reactive (WebFlux-based) — handles high concurrency non-blocking
 * - Easy integration with Spring Boot config management
 */
@SpringBootApplication
public class ApiGatewayApplication {
    public static void main(String[] args) {
        SpringApplication.run(ApiGatewayApplication.class, args);
    }
}


// ─── GatewaySecurityConfig.java ───────────────────────────────────────────────
package com.retailhub.gateway.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;

@Configuration
@EnableWebFluxSecurity
public class GatewaySecurityConfig {

    @Bean
    public SecurityWebFilterChain springSecurityFilterChain(ServerHttpSecurity http) {
        http
            .csrf(ServerHttpSecurity.CsrfSpec::disable)
            .authorizeExchange(exchanges -> exchanges
                .pathMatchers("/actuator/health").permitAll()
                .anyExchange().authenticated()
            )
            .oauth2ResourceServer(oauth2 -> oauth2
                .jwt(jwt -> {}) // Validate Azure AD JWT
            );
        return http.build();
    }
}


// ─── AuthHeaderFilter.java ─────────────────────────────────────────────────
package com.retailhub.gateway.filter;

import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.factory.AbstractGatewayFilterFactory;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

/**
 * Extracts employee info from validated JWT and forwards it as headers
 * to downstream microservices. Services trust these headers instead of
 * re-validating the token themselves (saves CPU per request).
 *
 * X-Employee-Id:   sub claim (Azure AD user OID)
 * X-Employee-Role: roles claim (e.g. STORE_MANAGER)
 * X-Store-Id:      custom claim added during Azure AD token issuance
 */
@Component
public class AuthHeaderFilter extends AbstractGatewayFilterFactory<AuthHeaderFilter.Config> {

    public AuthHeaderFilter() { super(Config.class); }

    @Override
    public GatewayFilter apply(Config config) {
        return (exchange, chain) ->
            ReactiveSecurityContextHolder.getContext()
                .map(ctx -> (Jwt) ctx.getAuthentication().getPrincipal())
                .map(jwt -> {
                    var request = exchange.getRequest().mutate()
                        .header("X-Employee-Id",   jwt.getSubject())
                        .header("X-Employee-Role", String.valueOf(jwt.getClaim("roles")))
                        .header("X-Store-Id",      jwt.getClaim("extension_storeId") != null
                                                   ? jwt.getClaim("extension_storeId").toString()
                                                   : "STORE-DEFAULT")
                        .build();
                    return exchange.mutate().request(request).build();
                })
                .flatMap(chain::filter);
    }

    public static class Config {}
}
