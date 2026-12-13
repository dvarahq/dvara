/*
 * Copyright 2026 DVARA Labs, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.dvarahq.gateway.security.actuator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * Dedicated {@link SecurityFilterChain} for {@code /actuator/**}.
 *
 * <p>Top-priority chain ({@code @Order(0)}) that takes ownership of
 * every {@code /actuator/*} request before any mode-specific chain
 * (OIDC, built-in, SAML) sees it. The mode-specific chains keep their
 * own ordering for {@code /v1/**} and any console pages; this chain
 * is the single source of truth for actuator
 * authentication regardless of which auth mode the install runs.
 *
 * <p>Rules ("Health-endpoint decision"):
 * <ul>
 *   <li>{@code permitAll} on {@code /actuator/health},
 *       {@code /actuator/health/liveness},
 *       {@code /actuator/health/readiness}, {@code /actuator/info}</li>
 *   <li>{@code authenticated} on {@code /actuator/prometheus} via
 *       {@link ActuatorAuthProperties#getMetricsApiKey()}</li>
 *   <li>{@code authenticated} on everything else under
 *       {@code /actuator/**} via {@link ActuatorAuthProperties#getApiKey()}</li>
 * </ul>
 * Per-path key selection happens inside {@link ActuatorBearerFilter}.
 *
 * <p>This autoconfig is independent of every other security setting —
 * actuator endpoints must be locked down on every install regardless of how the rest of the auth
 * surface is configured. {@link ConditionalOnClass} only gates on
 * Spring Security being on the classpath so the autoconfig is silent in
 * unit tests that don't pull the security module.
 *
 * <p><strong>With a permit-all chain:</strong> a dev-mode chain that permits
 * "any request" must leave {@code /actuator/**} out of its security matcher;
 * Spring Security 6+ refuses to publish an "any request" chain before a more
 * specific one ({@code UnreachableFilterChainException}). This chain owns
 * the actuator surface in every mode.
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass(SecurityFilterChain.class)
@EnableConfigurationProperties(ActuatorAuthProperties.class)
public class ActuatorSecurityAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ActuatorSecurityAutoConfiguration.class);

    @Bean
    ActuatorBearerFilter actuatorBearerFilter(ActuatorAuthProperties props, Environment env) {
        refuseTheSameKeyForBoth(props);
        warnIfKeysUnset(props, env);
        return new ActuatorBearerFilter(props);
    }

    /**
     * Keeps the bearer filter out of the servlet container.
     *
     * <p>Boot adds every {@code Filter} bean to the container for all URLs unless a registration
     * exists for it. Without this one the filter also ran on every request outside
     * {@code /actuator/**}, and a request carrying the actuator key there had its security-context
     * principal replaced for the rest of the request. It belongs only in the chain below.
     */
    @Bean
    FilterRegistrationBean<ActuatorBearerFilter> actuatorBearerFilterRegistration(
            ActuatorBearerFilter actuatorBearerFilter) {
        FilterRegistrationBean<ActuatorBearerFilter> registration =
                new FilterRegistrationBean<>(actuatorBearerFilter);
        registration.setEnabled(false);
        return registration;
    }

    /** Startup ERROR when {@code show-details: always}. The refusal itself is the indicator below.
     *  See {@link HealthShowDetailsStartupGuard}. */
    @Bean
    HealthShowDetailsStartupGuard healthShowDetailsStartupGuard() {
        return new HealthShowDetailsStartupGuard();
    }

    /**
     * Readiness while {@code show-details} would leak health detail anonymously.
     *
     * <p>A health indicator rather than the availability event the guard publishes, because Boot
     * publishes {@code ACCEPTING_TRAFFIC} on the instruction after {@code ApplicationReadyEvent}
     * and overwrites any refusal raised from a listener — so the guard logged and the pod served.
     * Same correction, and same reasoning, as {@code BundleReadinessIndicator}.
     *
     * <p>Nested and conditional on the actuator being present: this module does not require it, and
     * the security chain above must keep working on an application that has no actuator at all.
     */
    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.boot.health.contributor.HealthIndicator")
    static class HealthShowDetailsReadinessConfiguration {

        @Bean(HealthShowDetailsIndicator.NAME)
        org.springframework.boot.health.contributor.HealthIndicator healthShowDetails(Environment environment) {
            return new HealthShowDetailsIndicator(environment);
        }

        @Bean
        HealthShowDetailsReadinessGroup healthShowDetailsReadinessGroup() {
            return new HealthShowDetailsReadinessGroup();
        }
    }

    // The legacy `gateway.control-plane.api-key` (env: GATEWAY_CONTROL_PLANE_API_KEY)
    // alias was dropped in 1.0.0-GA per audit § K (one-release
    // window closes at GA). Operators must use DVARA_ACTUATOR_API_KEY.

    @Bean
    @Order(0)
    SecurityFilterChain actuatorSecurityFilterChain(HttpSecurity http,
                                                     ActuatorBearerFilter actuatorBearerFilter) throws Exception {
        return http
                .securityMatcher("/actuator/**")
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .anonymous(a -> {})                      // anonymous principal so permitAll matchers work
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .addFilterBefore(actuatorBearerFilter, UsernamePasswordAuthenticationFilter.class)
                .authorizeHttpRequests(a -> a
                        .requestMatchers(
                                "/actuator/health",
                                "/actuator/health/liveness",
                                "/actuator/health/readiness",
                                "/actuator/info").permitAll()
                        .anyRequest().authenticated())
                // Anonymous + bearer-token auth → unauthenticated paths should
                // surface as 401 (the operator is missing a credential), not
                // Spring's default 403 (which signals "authenticated but not
                // authorized"). The bearer scheme also matches the WWW-Auth
                // contract that Prometheus / the control plane expect.
                .exceptionHandling(e -> e.authenticationEntryPoint(
                        new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .build();
    }

    /**
     * The metrics key goes to every Prometheus scraper. With the same value as the operator key, each scraper
     * could also read {@code /actuator/gateway-status} and every other operator path, so the same value for both
     * refuses the start. The open gateway refuses it the same way. When either key is blank there is
     * nothing to compare. The message names the settings and never prints the key.
     */
    static void refuseTheSameKeyForBoth(ActuatorAuthProperties props) {
        String apiKey = props.getApiKey();
        String metricsApiKey = props.getMetricsApiKey();
        if (apiKey.isBlank() || metricsApiKey.isBlank()) {
            return;
        }
        if (apiKey.equals(metricsApiKey)) {
            throw new IllegalStateException("dvara.actuator.metrics-api-key (DVARA_ACTUATOR_METRICS_API_KEY)"
                    + " must differ from dvara.actuator.api-key (DVARA_ACTUATOR_API_KEY), but both have the"
                    + " same value. The metrics key goes to every Prometheus scraper, and with the same value"
                    + " each scraper could also read /actuator/gateway-status. Generate a second key, for"
                    + " example with `openssl rand -base64 32`.");
        }
    }

    /** Operator guardrail: log a clear WARN at startup if either key
     *  is unset, since the authenticated actuator paths will silently
     *  401 every call until configured. A clean explanation here saves
     *  the "why is the control plane's dashboard pill red?" investigation. */
    private void warnIfKeysUnset(ActuatorAuthProperties props, Environment env) {
        if (props.getApiKey().isBlank()) {
            log.warn("dvara.actuator.api-key is unset — authenticated actuator endpoints "
                    + "(/actuator/gateway-status, others) will 401 every call. "
                    + "Set DVARA_ACTUATOR_API_KEY to a shared secret (e.g. `openssl rand -base64 32`) "
                    + "on every DVARA app.");
        }
        if (props.getMetricsApiKey().isBlank()) {
            log.warn("dvara.actuator.metrics-api-key is unset — /actuator/prometheus will 401 every "
                    + "scrape. Set DVARA_ACTUATOR_METRICS_API_KEY to a DISTINCT shared secret "
                    + "(generate with `openssl rand -base64 32` — must differ from DVARA_ACTUATOR_API_KEY) "
                    + "and configure your Prometheus scrape job's bearer_token_file accordingly.");
        }
    }
}
