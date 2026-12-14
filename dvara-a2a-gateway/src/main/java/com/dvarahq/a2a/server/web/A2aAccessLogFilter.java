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

import com.dvarahq.core.plane.GatewayPlane;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.util.Locale;
import java.util.Set;

/**
 * One access-log line for every {@code /a2a/**} request, modelled on {@code McpAccessLogFilter}.
 *
 * <p>The A2A plane logged a line per governed hop ({@code com.dvarahq.a2a.hop}, Q3-03-8), but only for a hop that
 * reached the audit filter. A refusal before it (a bad key, a scope, an unknown agent) left no operational trace
 * outside the audit chain, and the open runtime's access log owns only LLM paths. This line is written for every
 * request, allowed or refused, with its final status.
 *
 * <p>Fields: method, route (the route template, never the raw path), operation, status, latency, workspace, target
 * agent, session, error code and the A2A version served. {@code trace_id} comes from the MDC, where
 * {@link A2aTraceIdFilter} leaves it for the open trace filter around both to remove; with no such filter it
 * is added from the request. It never logs a key, a delegated token, a delegation chain or message content.
 */
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class A2aAccessLogFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(A2aAccessLogFilter.class);

    /** The {@link A2aRequest} the controller built, set so the plane's filters can attribute the request. */
    public static final String ATTR_REQUEST = "a2a.request";
    /** The refusal or failure code, set by the controller or the exception advice. */
    public static final String ATTR_ERROR_CODE = "a2a.errorCode";
    /** The JSON-RPC code of the error the request was answered with, set beside the plane's code. */
    public static final String ATTR_RPC_CODE = "a2a.rpcCode";
    /** That error's reason: its {@code ErrorInfo} reason at 1.0, the same reason worked out at 0.3. */
    public static final String ATTR_ERROR_REASON = "a2a.errorReason";

    /** The operations a route under {@code /a2a/{agentId}/} can name; anything else is {@code other}. */
    private static final Set<String> OPERATIONS = Set.of(
            "message:send", "message:stream", "tasks:get", "tasks:list", "tasks:cancel", "tasks:resubscribe",
            "pushConfig:set", "pushConfig:get", "pushConfig:list", "pushConfig:delete");

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !GatewayPlane.A2A.owns(path(request));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long startNanos = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            long latencyMs = (System.nanoTime() - startNanos) / 1_000_000;
            try {
                String operation = operation(request);
                A2aRequest a2a = request.getAttribute(ATTR_REQUEST) instanceof A2aRequest r ? r : null;
                String route = route(request, operation);
                var line = log.atInfo();
                if (org.slf4j.MDC.get(A2aTraceIdFilter.MDC_TRACE_ID) == null
                        && request.getAttribute(A2aTraceIdFilter.ATTR) instanceof String traceId) {
                    line = line.addKeyValue("trace_id", traceId);   // That filter now runs inside this one
                }
                line
                        .addKeyValue("method", request.getMethod())
                        .addKeyValue("route", route)
                        .addKeyValue("operation", operation)
                        .addKeyValue("status", response.getStatus())
                        .addKeyValue("latency_ms", latencyMs)
                        .addKeyValue("workspace_id", a2a != null ? a2a.getWorkspaceId() : null)
                        .addKeyValue("agent_id", a2a != null ? a2a.getTargetAgentId() : null)
                        // The hop's session, minted or not; the MDC holds only a caller-supplied one.
                        .addKeyValue("session_id", a2a != null ? a2a.getSessionId() : null)
                        .addKeyValue("error_code", errorCode(request))
                        // A JSON-RPC error is answered with 200 by default, so its class is here, not in status.
                        .addKeyValue("rpc_code", request.getAttribute(ATTR_RPC_CODE))
                        .addKeyValue("error_reason", request.getAttribute(ATTR_ERROR_REASON))
                        // The A2A version the request was served in; absent on a refused version.
                        .addKeyValue("a2a_version", request.getAttribute(A2aVersionFilter.ATTR_VERSION))
                        // The JSON-RPC method the caller named on the JSON-RPC endpoint; absent on a route.
                        .addKeyValue("a2a_method", a2a != null ? a2a.getCallerMethod() : null)
                        .log("A2A request completed: {} {} {} ({} ms)", request.getMethod(), route,
                                response.getStatus(), latencyMs);
            } catch (RuntimeException e) {
                log.warn("Failed to write the A2A access-log line: {}", e.getClass().getSimpleName());
            }
        }
    }

    static String path(HttpServletRequest request) {
        // The decoded path Spring MVC routes on, so a percent-encoded /a2a/ request is still logged.
        return UrlPathHelper.defaultInstance.getPathWithinApplication(request);
    }

    /**
     * The operation a path names, from a fixed set so it is safe as a metric label: one of the routes, {@code agent-card},
     * or {@code other}.
     */
    static String operation(String path) {
        if (path == null) {
            return "other";
        }
        if (path.endsWith("/.well-known/agent-card.json")) {
            return "agent-card";
        }
        if (path.equals(A2aArdController.PATH)) {
            return "ard";
        }
        if (path.equals(com.dvarahq.gateway.core.a2a.card.A2aCardSigner.JWKS_PATH)) {
            return "jwks";
        }
        int slash = path.lastIndexOf('/');
        String last = slash >= 0 ? path.substring(slash + 1) : path;
        return OPERATIONS.contains(last) ? last : "other";
    }

    /**
     * The operation of a request: its route's, or, on the JSON-RPC endpoint ({@code POST /a2a/{agentId}}), the
     * route of the method the controller resolved. The same fixed set either way, so a hop counts under the same
     * label whichever way it came in.
     */
    static String operation(HttpServletRequest request) {
        String byPath = operation(path(request));
        if ("other".equals(byPath) && request.getAttribute(ATTR_REQUEST) instanceof A2aRequest a2a
                && a2a.getCallerMethod() != null) {
            com.dvarahq.a2a.core.A2aMethods.Method m = com.dvarahq.a2a.core.A2aMethods.byOperation(a2a.getOperation());
            if (m != null && m.route() != null && OPERATIONS.contains(m.route())) {
                return m.route();
            }
        }
        return byPath;
    }

    /** The route template, and {@code /a2a/{agentId}} for the JSON-RPC endpoint (with a trailing slash too). */
    static String route(HttpServletRequest request, String operation) {
        String path = path(request);
        int next = path == null ? -1 : path.indexOf('/', "/a2a/".length());
        if (path != null && path.startsWith("/a2a/") && (next < 0 || next == path.length() - 1)
                && next != "/a2a/".length()
                && path.length() > "/a2a/".length()) {
            return "/a2a/{agentId}";
        }
        return route(operation);
    }

    /** The route template: {@code /a2a/{agentId}/message:send}. The agent id and any id in the path are left out. */
    static String route(String operation) {
        return switch (operation) {
            case "agent-card" -> "/a2a/{agentId}/.well-known/agent-card.json";
            case "ard" -> A2aArdController.PATH;
            case "jwks" -> com.dvarahq.gateway.core.a2a.card.A2aCardSigner.JWKS_PATH;
            case "other" -> "/a2a/**";
            default -> "/a2a/{agentId}/" + operation;
        };
    }

    /**
     * Notes the JSON-RPC code and reason of an error response for this filter and {@link A2aMetricsFilter}.
     * {@code setter} sets a request attribute: the request's own, or the request context's in an exception advice.
     * Nothing is noted for an answer that is not a JSON-RPC error.
     */
    static void noteRpcError(java.util.function.BiConsumer<String, Object> setter, java.util.Map<?, ?> envelope) {
        if (envelope == null || !(envelope.get("error") instanceof java.util.Map<?, ?> error)
                || !(error.get("code") instanceof Number code)) {
            return;
        }
        setter.accept(ATTR_RPC_CODE, code.intValue());
        String reason = com.dvarahq.a2a.core.A2aRpcErrors.reason(error);
        if (reason != null) {
            setter.accept(ATTR_ERROR_REASON, reason);
        }
    }

    /** The JSON-RPC code the request's error carried, or null when it was not answered with one. */
    static Integer rpcCode(HttpServletRequest request) {
        return request.getAttribute(ATTR_RPC_CODE) instanceof Integer code ? code : null;
    }

    /** The lower-case error code the request ended with, or null. */
    static String errorCode(HttpServletRequest request) {
        Object code = request.getAttribute(ATTR_ERROR_CODE);
        return code != null ? code.toString().toLowerCase(Locale.ROOT) : null;
    }
}
