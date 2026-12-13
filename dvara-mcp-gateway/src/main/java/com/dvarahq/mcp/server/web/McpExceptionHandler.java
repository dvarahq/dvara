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
package com.dvarahq.mcp.server.web;

import com.dvarahq.core.plane.GatewayPlane;
import com.dvarahq.core.exception.GatewayException;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.Map;

// Deliberately UNSCOPED, and it must stay that way: handleNotFound below serves paths
// that matched no controller at all, and a basePackages-scoped advice is never consulted for those.
// The GatewayException handling that DID need scoping now lives in McpGatewayExceptionAdvice.
//
// Explicit order, because this class carries @ExceptionHandler(Exception.class) and so
// matches EVERY exception, including the Spring-MVC ones raised before a controller is selected.
// Left on the implicit LOWEST_PRECEDENCE it tied with GlobalExceptionHandler, and the winner was
// decided by bean discovery order: whichever came first answered a wrong HTTP method, as 405 or
// as 500. See the ordering note on GlobalExceptionHandler for the full reasoning.
//
// That order kept GlobalExceptionHandler first, so in the MVC resolver this class was never
// reached and every /mcp/ error came back in the LLM envelope. PlaneExceptionResolver now answers an /mcp/
// path with this package's advices before the MVC resolver runs, which is why this class handles the Spring
// MVC family (405, 415, 406, unreadable body) itself. The order still matters for every other path: it keeps
// this catch-all behind GlobalExceptionHandler, so it never answers a /v1/ error.
@org.springframework.core.annotation.Order(org.springframework.core.Ordered.LOWEST_PRECEDENCE - 20)
@RestControllerAdvice
public class McpExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(McpExceptionHandler.class);

    /**
     * Spring's built-in "no handler / no static resource" exceptions
     * for non-existent paths must propagate as 404, not be swallowed by
     * the catch-all below. Surfaced when actuator endpoints excluded via
     * {@code management.endpoints.web.exposure.exclude} (e.g.
     * {@code /actuator/env}, {@code /actuator/heapdump}) are probed by an
     * authenticated caller — the actuator chain accepts the Bearer, but
     * the endpoint isn't registered, so MVC raises
     * {@link NoResourceFoundException}. Without this handler the catch-all
     * below turned every unknown path on the MCP Gateway into a 500 with a
     * misleading {@code mcp_internal_error} body. Mirror of Spring Boot's
     * default {@code DefaultErrorAttributes} status mapping for these
     * exception types.
     *
     * <p>The envelope is chosen by the request's PATH, not by which application is running.
     *
     * <p>Today this process only serves {@code /mcp/}, so the answer is unchanged for every path a
     * client would legitimately send. It matters once the three planes share a port: an unmatched
     * {@code /v1/…} must come back in the LLM plane's envelope and an unmatched {@code /a2a/…} in
     * A2A's, so a client that speaks one protocol can parse the response even when it has the URL
     * wrong — which is exactly when it needs to.</p>
     *
     * <p>A path no plane claims ({@code /foo}) gets a neutral envelope rather than this one's.
     * Inventing a plane for it would tell the caller something untrue about where their request
     * went.</p>
     */
    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<Map<String, Object>> handleNotFound(Exception ex,
                                                               HttpServletResponse response) {
        String traceId = response.getHeader(McpTraceIdFilter.HEADER);
        GatewayPlane plane = GatewayPlane.resolve(failedPath(ex));
        if (plane != GatewayPlane.MCP) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", Map.of(
                            "message", "Not found",
                            "type", "not_found_error",
                            "code", "not_found",
                            "trace_id", traceId != null ? traceId : "")));
        }
        // Don't log at ERROR — bots probe missing paths constantly and the
        // resulting noise would drown out genuine errors. DEBUG only.
        log.debug("404 on MCP gateway: {}", ex.getMessage());
        noteErrorCode("mcp_not_found");

        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of("error", Map.of(
                        "message", "Not found",
                        "type", "mcp_error",
                        "code", "mcp_not_found",
                        "trace_id", traceId != null ? traceId : "")));
    }

    /**
     * A body that is not JSON is the caller's mistake, answered as a 400 in this plane's envelope. It went to
     * the LLM plane's handler as {@code invalid_json} before {@code PlaneExceptionResolver} routed {@code /mcp/}
     * errors here.
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadable(HttpMessageNotReadableException ex,
                                                                HttpServletResponse response) {
        log.debug("Unreadable MCP request body: {}", ex.getClass().getSimpleName());
        return envelope(HttpStatus.BAD_REQUEST, null, "mcp_invalid_json",
                "The request body is not valid JSON.", response);
    }

    /**
     * Everything else. A Spring MVC exception that carries its own status (405, 415, 406, 413, a missing
     * parameter) keeps that status and its headers, such as {@code Allow} on a 405, with a code named after
     * the status. Only an exception that carries none is an unexpected 500.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleGeneric(Exception ex,
                                                              HttpServletResponse response) {
        if (ex instanceof ErrorResponse spring) {
            HttpStatusCode status = spring.getStatusCode();
            String detail = spring.getBody().getDetail();
            log.debug("MCP request refused by Spring MVC with {}: {}", status.value(), ex.getMessage());
            return envelope(status, spring.getHeaders(), "mcp_" + statusName(status),
                    detail != null ? detail : "The request could not be served", response);
        }
        String traceId = response.getHeader(McpTraceIdFilter.HEADER);
        log.error("Unexpected MCP gateway error [trace_id={}]: {}", traceId, ex.getMessage(), ex);
        return envelope(HttpStatus.INTERNAL_SERVER_ERROR, null, "mcp_internal_error",
                "An unexpected error occurred", response);
    }

    private static ResponseEntity<Map<String, Object>> envelope(HttpStatusCode status, HttpHeaders headers,
                                                                String code, String message,
                                                                HttpServletResponse response) {
        noteErrorCode(code);
        String traceId = response.getHeader(McpTraceIdFilter.HEADER);
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status);
        if (headers != null) {
            builder.headers(headers);
        }
        return builder.body(Map.of("error", Map.of(
                "message", message,
                "type", "mcp_error",
                "code", code,
                "trace_id", traceId != null ? traceId : "")));
    }

    /**
     * Records the code a refusal's body carries, for the plane's access log and {@code mcp_requests_total} and
     * {@code mcp_errors_total}. Every MCP refusal writer calls this, so the label is always the body's code in
     * lower case, as {@code A2aExceptionHandler.noteErrorCode} does for A2A. Read from the request context: an
     * {@code HttpServletRequest} parameter is what stopped this advice being invoked.
     */
    static void noteErrorCode(String code) {
        if (code != null && org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
                instanceof org.springframework.web.context.request.RequestAttributes attributes) {
            attributes.setAttribute(McpAccessLogFilter.ATTR_ERROR_CODE, code.toLowerCase(java.util.Locale.ROOT),
                    org.springframework.web.context.request.RequestAttributes.SCOPE_REQUEST);
        }
    }

    /** {@code method_not_allowed} for a 405, and so on; {@code error} for a status Spring has no name for. */
    static String statusName(HttpStatusCode status) {
        HttpStatus known = HttpStatus.resolve(status.value());
        return known != null ? known.name().toLowerCase(java.util.Locale.ROOT) : "error";
    }

    static HttpStatus mapStatus(String code) {
        if (code == null) return HttpStatus.BAD_GATEWAY;

        return switch (code) {
            case "MCP_AUTH_REQUIRED", "MCP_AUTH_INVALID", "MCP_AUTH_REVOKED", "MCP_AUTH_EXPIRED" -> HttpStatus.UNAUTHORIZED;
            case "MCP_SERVER_NOT_FOUND", "MCP_TOOL_NOT_FOUND" -> HttpStatus.NOT_FOUND;
            case "MCP_SERVER_UNAVAILABLE" -> HttpStatus.SERVICE_UNAVAILABLE;
            case "MCP_NOT_AVAILABLE" -> HttpStatus.BAD_REQUEST;
            case "MCP_RATE_LIMIT_EXCEEDED" -> HttpStatus.TOO_MANY_REQUESTS;
            case "MCP_POLICY_DENIED", "SESSION_KILLED", "MCP_APPROVAL_DENIED", "MCP_CALLER_NOT_ALLOWED",
                 "USER_TOKEN_WRONG_WORKSPACE" -> HttpStatus.FORBIDDEN;
            case "USER_TOKEN_WRONG_AUDIENCE" -> HttpStatus.UNAUTHORIZED;
            // Untrusted content in the session may not lead to this consequential call. A decision: stop.
            case "MCP_PROVENANCE_DENIED" -> HttpStatus.FORBIDDEN;
            // The approval store is unreachable, so the default action refused the call. A refusal, not an
            // upstream failure: 502 is retryable, and clients retried against a control plane that was down.
            case "MCP_APPROVAL_UNAVAILABLE" -> HttpStatus.FORBIDDEN;
            // The call needs a person's approval and this gateway has no approval step. A refusal, not a wait.
            case "MCP_APPROVAL_NOT_INSTALLED" -> HttpStatus.FORBIDDEN;
            case "MCP_PII_DETECTED", "MCP_ATTRIBUTION_INVALID" -> HttpStatus.BAD_REQUEST;
            case "AGENT_LOOP_DETECTED" -> HttpStatus.TOO_MANY_REQUESTS;
            case "MCP_APPROVAL_TIMEOUT" -> HttpStatus.REQUEST_TIMEOUT;
            // Nobody decided in time and the approval waits in the queue. Not a refusal yet: the same call is
            // let through once a person approves it.
            case "MCP_APPROVAL_PARKED" -> HttpStatus.CONFLICT;
            default -> HttpStatus.BAD_GATEWAY;
        };
    }

    static String ensureMcpPrefix(String code) {
        if (code == null) return "mcp_unknown_error";
        if (code.toLowerCase().startsWith("mcp_")) return code;
        return "mcp_" + code;
    }
    /**
     * The path that failed to resolve, taken from the exception rather than from the request.
     *
     * <p>Injecting {@code HttpServletRequest} as a third handler parameter made this advice stop
     * being invoked at all — a bodiless 404 rather than either envelope. Reading it off the
     * exception avoids that entirely, and is the better source anyway: it is the path Spring could
     * not route, not whatever the current request happens to be.</p>
     *
     * <p>{@code NoResourceFoundException.getResourcePath()} has <b>no leading slash</b>
     * ("No static resource mcp/no/such/route"), so it is normalised — without that every prefix
     * comparison silently fails and every 404 falls to the neutral envelope, which would look like
     * the feature working for paths no plane claims and failing for the ones that matter.</p>
     */
    private static String failedPath(Exception ex) {
        if (ex instanceof NoResourceFoundException nrf) {
            String p = nrf.getResourcePath();
            return p == null ? "" : (p.startsWith("/") ? p : "/" + p);
        }
        if (ex instanceof NoHandlerFoundException nhf) {
            return nhf.getRequestURL();
        }
        return "";
    }

}
