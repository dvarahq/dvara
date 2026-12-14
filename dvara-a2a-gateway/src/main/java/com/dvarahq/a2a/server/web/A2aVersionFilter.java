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
package com.dvarahq.a2a.server.web;

import com.dvarahq.a2a.core.A2aProtocolVersions;
import com.dvarahq.core.plane.GatewayPlane;
import com.dvarahq.core.util.JsonMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reads the A2A protocol version of every {@code /a2a/**} request, and refuses a version the gateway does not
 * serve.
 *
 * <p>The version is the {@code A2A-Version} header, else the {@code A2A-Version} query parameter, else 0.3 (A2A v1.0.1
 * §3.6). A served version is put on the request for the controller, which copies it onto the hop, and counted in
 * {@code a2a_requests_by_protocol_version_total{version}}. A version the gateway does not serve is refused here, before
 * authentication and before any governance, with the spec's {@code VersionNotSupportedError}: a JSON-RPC error
 * {@code -32009} (HTTP 200 on a {@code POST} by default; 400 with {@code a2a.protocol.json-rpc-error-status=refusal}
 * and on any other method) whose {@code data.supportedVersions} lists what the gateway serves. The refusal is in the
 * plane's access log and in {@code a2a_requests_total} with {@code error_code="a2a_version_not_supported"}.
 *
 * <p>It runs inside the access-log and metrics filters, so a refusal is logged and counted like any other. Two routes
 * are left alone: the Agent Card ({@code /.well-known/agent-card.json}), which a client reads to learn the versions in
 * the first place, and {@code push:notify}, where a peer delivers a push notification and is not an A2A client of the
 * gateway.
 */
@Order(Ordered.HIGHEST_PRECEDENCE + 3)
public class A2aVersionFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(A2aVersionFilter.class);

    /** The version the request is served in, a {@code Major.Minor} the gateway serves. */
    public static final String ATTR_VERSION = "a2a.protocolVersion";
    /** Where the version came from: {@code header}, {@code parameter} or {@code none}. */
    public static final String ATTR_VERSION_SOURCE = "a2a.protocolVersionSource";

    private final ObjectProvider<A2aProtocolVersions> versions;
    private final ObjectProvider<MeterRegistry> registry;

    /** The HTTP status of the JSON-RPC refusal; the default (200) when there is no bean. */
    private final ObjectProvider<com.dvarahq.a2a.core.A2aRpcErrorStatus> rpcErrorStatus;

    public A2aVersionFilter(ObjectProvider<A2aProtocolVersions> versions, ObjectProvider<MeterRegistry> registry) {
        this(versions, registry, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public A2aVersionFilter(ObjectProvider<A2aProtocolVersions> versions, ObjectProvider<MeterRegistry> registry,
                            ObjectProvider<com.dvarahq.a2a.core.A2aRpcErrorStatus> rpcErrorStatus) {
        this.versions = versions;
        this.registry = registry;
        this.rpcErrorStatus = rpcErrorStatus;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = A2aAccessLogFilter.path(request);
        if (!GatewayPlane.A2A.owns(path)) {
            return true;
        }
        // The ARD manifest is not an A2A operation: it lists agents, in ARD's shape, whatever version a client
        // speaks.
        return path.endsWith("/.well-known/agent-card.json") || path.contains("/push:notify/")
                || path.equals(A2aArdController.PATH)
                || path.equals(com.dvarahq.gateway.core.a2a.card.A2aCardSigner.JWKS_PATH);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        A2aProtocolVersions policy = versions.getIfAvailable(A2aProtocolVersions::defaults);
        A2aProtocolVersions.Resolution resolved = policy.resolve(
                request.getHeader(A2aProtocolVersions.HEADER), queryParameter(request.getQueryString()));
        count(resolved.supported() ? resolved.version() : A2aProtocolVersions.UNSUPPORTED);
        if (!resolved.supported()) {
            refuse(request, response, resolved, policy);
            return;
        }
        request.setAttribute(ATTR_VERSION, resolved.version());
        request.setAttribute(ATTR_VERSION_SOURCE, resolved.source().label());
        chain.doFilter(request, response);
    }

    /** The served version a request was read as, or 0.3 when this filter did not run for it. */
    public static String version(HttpServletRequest request) {
        return request.getAttribute(ATTR_VERSION) instanceof String v ? v : A2aProtocolVersions.DEFAULT;
    }

    /** Where the version came from, or {@code none} when this filter did not run for the request. */
    public static String source(HttpServletRequest request) {
        return request.getAttribute(ATTR_VERSION_SOURCE) instanceof String s
                ? s : A2aProtocolVersions.Source.NONE.label();
    }

    /**
     * The {@code A2A-Version} query parameter, read from the query string only. {@code getParameter} would also read a
     * form body, which is the controller's to read.
     */
    static String queryParameter(String query) {
        if (query == null || query.isEmpty()) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String name = eq >= 0 ? pair.substring(0, eq) : pair;
            if (A2aProtocolVersions.HEADER.equalsIgnoreCase(decode(name))) {
                return eq >= 0 ? decode(pair.substring(eq + 1)) : "";
            }
        }
        return null;
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return s;
        }
    }

    private void refuse(HttpServletRequest request, HttpServletResponse response,
                        A2aProtocolVersions.Resolution resolved, A2aProtocolVersions policy) throws IOException {
        String traceId = request.getAttribute(A2aTraceIdFilter.ATTR) instanceof String t ? t : "";
        request.setAttribute(A2aAccessLogFilter.ATTR_ERROR_CODE, A2aProtocolVersions.REFUSED_CODE);
        log.debug("A2A request refused: version '{}' is not served (served: {})", resolved.requested(),
                policy.served());

        Map<String, Object> envelope = refusal(resolved, policy, traceId);

        A2aAccessLogFilter.noteRpcError(request::setAttribute, envelope);
        // A POST is a JSON-RPC call, so its error is answered with 200 by default; anything else keeps 400.
        com.dvarahq.a2a.core.A2aRpcErrorStatus mode = com.dvarahq.a2a.core.A2aRpcErrorStatus.orDefault(
                rpcErrorStatus != null ? rpcErrorStatus.getIfAvailable() : null);
        response.setStatus("POST".equals(request.getMethod())
                ? mode.status(HttpServletResponse.SC_BAD_REQUEST) : HttpServletResponse.SC_BAD_REQUEST);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(JsonMapper.instance().writeValueAsString(envelope));
    }

    /**
     * The {@code VersionNotSupportedError} envelope for a version the gateway does not serve. The Agent Card
     * refuses an unserved {@code A2A-Version} with the same body.
     */
    static Map<String, Object> refusal(A2aProtocolVersions.Resolution resolved, A2aProtocolVersions policy,
                                       String traceId) {
        // The shape follows the version the caller named: a 0.x caller reads data as an object, any other the
        // 1.0 ErrorInfo array.
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("requestedVersion", resolved.requested());
        extra.put("supportedVersions", policy.served());
        return com.dvarahq.a2a.core.A2aRpcErrors.response(null,
                com.dvarahq.a2a.core.A2aRpcErrors.error(resolved.requested(),
                        A2aProtocolVersions.VERSION_NOT_SUPPORTED_CODE, A2aProtocolVersions.REFUSED_CODE,
                        "A2A protocol version " + resolved.requested() + " is not supported. Supported versions: "
                                + String.join(", ", policy.served()), traceId, extra));
    }

    private void count(String version) {
        MeterRegistry meters = registry.getIfAvailable();
        if (meters == null) {
            return;
        }
        try {
            Counter.builder("a2a_requests_by_protocol_version_total")
                    .description("A2A requests by the protocol version they named; 'unsupported' for a refused one")
                    .tag("version", version)
                    .register(meters)
                    .increment();
        } catch (RuntimeException e) {
            // A metrics failure must never break the request it describes (the McpMetrics rule).
            log.warn("Failed to count an A2A request by version: {}", e.getClass().getSimpleName());
        }
    }
}
