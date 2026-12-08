package com.calendar.gateway.configuration;

import com.calendar.gateway.exception.ProblemAccessDeniedHandler;
import com.calendar.gateway.exception.ProblemAuthenticationEntryPoint;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher.MatchResult;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsConfigurationSource;
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.ArrayList;
import java.util.Collections;

@Configuration
@EnableWebFluxSecurity
public class WebFluxSecurityConfig {

    @Value("${spring.security.oauth2.resourceserver.jwt.issuer-uri}")
    private String publicIssuer;

    @Value("${spring.security.oauth2.resourceserver.jwt.jwk-set-uri}")
    private String internalJwkSetUri;

    @Value("${spring.security.oauth2.resourceserver.jwt.audiences:}")
    private List<String> audiences = List.of();

    // Exact origins only, comma separated: the web app plus the mobile app's WebView origins.
    @Value("${cors.allowed.origin}")
    private List<String> corsAllowedOrigins;

    /**
     * The management port's own chain: GET on the scrape and the two probe groups, nothing else.
     *
     * <p>Spring Security's {@code WebFilterChainProxy} does apply on the management port in WebFlux
     * (the child context's server uses the parent's web filters), so without this chain the API
     * chain below would ask Prometheus for a token. The port is safe to open this far because
     * nothing but the scraper reaches it: it is not a port of wely-gateway-service (8081 only),
     * the tunnel and wely-web's nginx target that Service, and the allow-gateway NetworkPolicy
     * admits only wely-prometheus on it. Everything else on the port is still denied, so a
     * mistake elsewhere — an endpoint exposed by accident, a route that matched — does not
     * become an unauthenticated way in.
     */
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public SecurityWebFilterChain managementSecurityFilterChain(ServerHttpSecurity http,
                                                                Environment environment,
                                                                ProblemAuthenticationEntryPoint authenticationEntryPoint,
                                                                ProblemAccessDeniedHandler accessDeniedHandler) {
        return http
                .securityMatcher(onManagementPort(environment))
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .authorizeExchange(exchanges -> exchanges
                        .pathMatchers(HttpMethod.GET, "/actuator/prometheus",
                                      "/actuator/health/liveness", "/actuator/health/readiness").permitAll()
                        .anyExchange().denyAll())
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler))
                .build();
    }

    /**
     * Matches a request received on the management port. The port is read per request: under
     * test it is only known once the server has started ({@code local.management.port}).
     */
    static ServerWebExchangeMatcher onManagementPort(Environment environment) {
        return exchange -> {
            Integer managementPort = environment.getProperty("local.management.port", Integer.class,
                    environment.getProperty("management.server.port", Integer.class));
            InetSocketAddress local = exchange.getRequest().getLocalAddress();
            boolean onManagementPort = managementPort != null && managementPort > 0
                    && local != null && local.getPort() == managementPort;
            return onManagementPort ? MatchResult.match() : MatchResult.notMatch();
        };
    }

    @Bean
    public SecurityWebFilterChain springSecurityFilterChain(ServerHttpSecurity http,
                                                           ProblemAuthenticationEntryPoint authenticationEntryPoint,
                                                           ProblemAccessDeniedHandler accessDeniedHandler) {
        return http
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .cors(Customizer.withDefaults())
                .authorizeExchange(exchanges -> exchanges
                        .pathMatchers(HttpMethod.OPTIONS).permitAll()
                        // Kubernetes probes: the kubelet carries no token. The two health groups,
                        // served on this port outside /actuator by Boot's additional-path (actuator
                        // itself is on the management port); reading only.
                        .pathMatchers(HttpMethod.GET, "/livez", "/readyz").permitAll()
                        .pathMatchers("/rsocket/**").permitAll()
                        .pathMatchers("/public/**").permitAll()
                        // An event's .ics, opened by a calendar app that carries no token: the
                        // short-lived link in the path is checked by wely-events. Reading only.
                        .pathMatchers(HttpMethod.GET, "/api/v1/events-service/public/calendar/*").permitAll()
                        // Called by the Auth0 post-login Action before any token exists, to provision
                        // the user's businessId; wely-users checks its X-Internal-Secret. This method
                        // and path only.
                        .pathMatchers(HttpMethod.POST, "/api/v1/user-service/profile/provision").permitAll()
                        // OpenAPI. These paths are not routed by the gateway — it forwards
                        // /api/v1/<service>/** and /rsocket only — so opening them here makes
                        // the documentation reachable in-cluster and in dev, and nowhere else.
                        .pathMatchers("/v3/api-docs", "/v3/api-docs/**", "/swagger-ui/**",
                                      "/swagger-ui.html", "/webjars/swagger-ui/**").permitAll()
                        .anyExchange().authenticated())
                // 401 and 403 answer our problem (GTW-REQ-001, GTW-REQ-002) rather than an empty
                // body. Set in both places: the resource server uses its own for a token that
                // fails validation, exceptionHandling covers a request that carries none.
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler))
                .oauth2ResourceServer(oauth2 -> oauth2
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler)
                        .jwt(Customizer.withDefaults()))
                .build();
    }

    @Bean
    public ReactiveJwtDecoder jwtDecoder() {
        NimbusReactiveJwtDecoder jwtDecoder = NimbusReactiveJwtDecoder.withJwkSetUri(internalJwkSetUri).build();

        jwtDecoder.setJwtValidator(jwtValidator(publicIssuer, audiences));
        return jwtDecoder;
    }

    /** Timestamps, issuer and audience; declaring our own decoder makes Boot skip its audience check, so it is redone here. */
    static OAuth2TokenValidator<Jwt> jwtValidator(String issuer, List<String> audiences) {
        List<OAuth2TokenValidator<Jwt>> validators = new ArrayList<>(
                List.of(new JwtTimestampValidator(), JwtValidators.createDefaultWithIssuer(issuer)));
        // An empty list disables the check (local dev), as Boot does.
        if (!audiences.isEmpty()) {
            validators.add(new JwtClaimValidator<List<String>>(JwtClaimNames.AUD,
                    aud -> aud != null && !Collections.disjoint(aud, audiences)));
        }
        return new DelegatingOAuth2TokenValidator<>(validators);
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(corsAllowedOrigins);
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS", "PATCH"));
        config.setAllowedHeaders(List.of("*"));
        config.setAllowCredentials(true);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }
}
