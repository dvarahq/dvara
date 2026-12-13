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

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * Bearer-token filter for {@code /actuator/**} endpoints.
 *
 * <p>Path-aware key selection — picks the right shared secret based
 * on the request URI:
 *
 * <ul>
 *   <li>{@code /actuator/prometheus} → validates against
 *       {@link ActuatorAuthProperties#getMetricsApiKey()}</li>
 *   <li>any other authenticated actuator path → validates against
 *       {@link ActuatorAuthProperties#getApiKey()}</li>
 * </ul>
 *
 * <p>The permit-all paths ({@code /actuator/health},
 * {@code /actuator/health/liveness}, {@code /actuator/health/readiness},
 * {@code /actuator/info}) are excluded by the surrounding
 * {@code SecurityFilterChain}'s {@code authorizeHttpRequests} rules,
 * not by this filter. The filter is only invoked for the
 * {@code authenticated()} matchers and either sets a synthetic
 * authentication on the security context or leaves it anonymous
 * (causing Spring Security to return 401).
 *
 * <p>Comparison uses {@link MessageDigest#isEqual} for constant-time
 * equality — no timing-attack hole on the token compare. A blank
 * configured key never matches anything (filter behaves as if no key
 * is configured: every request is anonymous → 401).
 */
public class ActuatorBearerFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ActuatorBearerFilter.class);
    private static final String BEARER_PREFIX = "Bearer ";
    private static final String PROMETHEUS_PATH = "/actuator/prometheus";
    private static final String ACTUATOR_PRINCIPAL = "actuator-bearer";
    private static final List<SimpleGrantedAuthority> ACTUATOR_AUTHORITY =
            List.of(new SimpleGrantedAuthority("ROLE_ACTUATOR"));

    private final ActuatorAuthProperties props;

    public ActuatorBearerFilter(ActuatorAuthProperties props) {
        this.props = props;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            chain.doFilter(request, response);
            return;
        }
        String presented = header.substring(BEARER_PREFIX.length()).trim();
        String expected = expectedKeyFor(request.getRequestURI());
        if (expected.isBlank() || presented.isBlank()) {
            // No configured key (or no presented value) → leave anonymous
            // so the authenticated() matcher returns 401. Don't WARN per
            // request — the deployment-time WARN in the autoconfig is the
            // operator-facing signal.
            chain.doFilter(request, response);
            return;
        }
        if (constantTimeEquals(presented, expected)) {
            var auth = new UsernamePasswordAuthenticationToken(
                    ACTUATOR_PRINCIPAL, null, ACTUATOR_AUTHORITY);
            SecurityContextHolder.getContext().setAuthentication(auth);
        } else {
            // Bad token. Don't set auth → the authenticated() matcher 401s.
            // Log at debug only — bots scan actuator paths constantly.
            log.debug("Actuator Bearer mismatch on {}", request.getRequestURI());
        }
        chain.doFilter(request, response);
    }

    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    private String expectedKeyFor(String path) {
        if (path != null && path.equals(PROMETHEUS_PATH)) {
            return props.getMetricsApiKey();
        }
        return props.getApiKey();
    }

    /** Constant-time string comparison via {@link MessageDigest#isEqual}.
     *  Both strings are converted to UTF-8 bytes; arrays of different
     *  lengths short-circuit to false but {@code MessageDigest.isEqual}
     *  documents that as a non-timing-leak property. Suitable for
     *  comparing tokens of identical declared length; the length
     *  difference here is a configuration error not a side channel. */
    private static boolean constantTimeEquals(String a, String b) {
        byte[] ab = a.getBytes(StandardCharsets.UTF_8);
        byte[] bb = b.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(ab, bb);
    }
}
