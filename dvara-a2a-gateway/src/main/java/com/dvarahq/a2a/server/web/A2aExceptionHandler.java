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

import com.dvarahq.a2a.core.A2aRpcErrors;
import com.dvarahq.core.plane.GatewayPlane;
import com.dvarahq.core.exception.GatewayException;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.Map;

/**
 * Maps {@link GatewayException} and Spring's not-found exceptions to JSON-RPC-style
 * error bodies for the A2A gateway. Mirrors {@code McpExceptionHandler}.
 */
// Deliberately UNSCOPED; see McpExceptionHandler. GatewayException moved to
// A2aGatewayExceptionAdvice.
//
// Explicit order for the same reason as McpExceptionHandler: an unscoped
// @ExceptionHandler(Exception.class) matches everything, so leaving it tied on the implicit
// LOWEST_PRECEDENCE let bean discovery order decide whether a wrong HTTP method got 405 or 500.
//
// That order kept GlobalExceptionHandler first, so this class was never reached and /a2a/ errors came
// back in the LLM envelope. PlaneExceptionResolver now answers an /a2a/ path with this package's advices first,
// which is why the catch-all below keeps the status of a Spring MVC exception (405, 415, 406) itself.
@org.springframework.core.annotation.Order(org.springframework.core.Ordered.LOWEST_PRECEDENCE - 10)
@RestControllerAdvice
public class A2aExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(A2aExceptionHandler.class);

    /** The HTTP status of a JSON-RPC error: 200 unless the setting restores the refusal's own. */
    private com.dvarahq.a2a.core.A2aRpcErrorStatus rpcErrorStatus = com.dvarahq.a2a.core.A2aRpcErrorStatus.DEFAULT;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRpcErrorStatus(com.dvarahq.a2a.core.A2aRpcErrorStatus rpcErrorStatus) {
        this.rpcErrorStatus = com.dvarahq.a2a.core.A2aRpcErrorStatus.orDefault(rpcErrorStatus);
    }

    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<Map<String, Object>> handleNotFound(Exception ex,
                                                              HttpServletResponse response) {
        String traceId = response.getHeader(A2aTraceIdFilter.HEADER);
        log.debug("404 on A2A gateway: {}", ex.getMessage());

        // The envelope follows the PATH, not which application is running. A path no plane
        // claims gets a neutral shape; claiming it for A2A would tell the caller their request
        // reached the A2A plane when nothing did.
        if (GatewayPlane.resolve(failedPath(ex)) != GatewayPlane.A2A) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", Map.of(
                            "message", "Not found",
                            "type", "not_found_error",
                            "code", "not_found",
                            "trace_id", traceId != null ? traceId : "")));
        }

        noteErrorCode("a2a_not_found");
        return refusal(HttpStatus.NOT_FOUND, "a2a_not_found", "Not found", traceId);
    }

    /**
     * A body that is not JSON reached the generic handler (a 500 and an ERROR log) in a plain {@code error}
     * object, while every other hop error is a JSON-RPC envelope. It is the caller's mistake, answered as one.
     */
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadable(Exception ex, HttpServletResponse response) {
        log.debug("Unreadable A2A request body: {}", ex.getClass().getSimpleName());
        String traceId = response.getHeader(A2aTraceIdFilter.HEADER);
        // JSON-RPC's own codes: -32700 for a body that is not JSON, -32600 for JSON that is not a request.
        boolean notJson = isParseFailure(ex);
        String code = notJson ? "a2a_parse_error" : "a2a_invalid_request";
        noteErrorCode(code);
        Map<String, Object> body = A2aRpcErrors.response(null, A2aRpcErrors.error(callerVersion(),
                notJson ? A2aRpcErrors.PARSE_ERROR : A2aRpcErrors.INVALID_REQUEST, code,
                notJson ? "The request body is not JSON" : "The request body is not a JSON-RPC 2.0 request",
                traceId, null));
        // The body was read as a JSON-RPC call, so its error is answered as one: 200 by default.
        return ResponseEntity.status(answerStatus(HttpStatus.BAD_REQUEST.value(), body, rpcErrorStatus)).body(body);
    }

    /**
     * Everything else. A Spring MVC exception that carries its own status (405, 415, 406, 413, a missing
     * parameter) keeps that status and its headers, such as {@code Allow} on a 405, with a code named after
     * the status. Only an exception that carries none is an unexpected 500.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleGeneric(Exception ex,
                                                             HttpServletResponse response) {
        String traceId = response.getHeader(A2aTraceIdFilter.HEADER);
        if (ex instanceof org.springframework.web.ErrorResponse spring) {
            org.springframework.http.HttpStatusCode status = spring.getStatusCode();
            HttpStatus known = HttpStatus.resolve(status.value());
            String detail = spring.getBody().getDetail();
            log.debug("A2A request refused by Spring MVC with {}: {}", status.value(), ex.getMessage());
            String code = "a2a_" + (known != null ? known.name().toLowerCase(java.util.Locale.ROOT) : "error");
            noteErrorCode(code);
            return ResponseEntity.status(status)
                    .headers(spring.getHeaders())
                    .body(body(status.value(), A2aRpcErrors.INVALID_REQUEST, code,
                            detail != null ? detail : "The request could not be served", traceId));
        }
        log.error("Unexpected A2A gateway error [trace_id={}]: {}", traceId, ex.getMessage(), ex);
        noteErrorCode("a2a_internal_error");
        ResponseEntity<Map<String, Object>> refusal = refusal(HttpStatus.INTERNAL_SERVER_ERROR, "a2a_internal_error",
                "An unexpected error occurred", traceId);
        // A JSON-RPC call's internal error is a JSON-RPC error: 200 by default, as the SDK's server answers it.
        return ResponseEntity.status(answerStatus(refusal.getStatusCode().value(), refusal.getBody(), rpcErrorStatus))
                .body(refusal.getBody());
    }

    /**
     * The status of an answer built here or in {@link A2aGatewayExceptionAdvice}: a JSON-RPC error response (to
     * a {@code POST}) gets the status {@code mode} gives, 200 by default; a plain-HTTP answer (the Agent Card, a
     * method no route takes) keeps {@code status}. Notes the JSON-RPC code and reason for the access log and metric.
     * A refusal made before the body is read as a call (405, 406, 413, 415: {@link #handleGeneric}) and a path no route
     * serves (404) do not come here: they are HTTP refusals, and keep their status in both modes.
     */
    static int answerStatus(int status, Map<String, Object> body, com.dvarahq.a2a.core.A2aRpcErrorStatus mode) {
        if (body == null || !"2.0".equals(body.get("jsonrpc")) || !(body.get("error") instanceof Map<?, ?>)) {
            return status;
        }
        if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes() instanceof
                org.springframework.web.context.request.RequestAttributes attributes) {
            A2aAccessLogFilter.noteRpcError((k, v) -> attributes.setAttribute(k, v,
                    org.springframework.web.context.request.RequestAttributes.SCOPE_REQUEST), body);
        }
        return com.dvarahq.a2a.core.A2aRpcErrorStatus.orDefault(mode).status(status);
    }

    /**
     * True when the body could not be parsed as JSON at all: Jackson's {@code StreamReadException} (2.x or 3.x, by name,
     * so the plane does not bind to one Jackson) somewhere in the causes. A body that parsed but is not an object is not.
     */
    static boolean isParseFailure(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause() == t ? null : t.getCause()) {
            for (Class<?> c = t.getClass(); c != null; c = c.getSuperclass()) {
                if (c.getSimpleName().equals("StreamReadException")) {
                    return true;
                }
            }
        }
        return false;
    }

    /** A refusal whose JSON-RPC code comes from the plane's table ({@link A2aRpcErrors}). */
    static ResponseEntity<Map<String, Object>> refusal(HttpStatus status, String code, String message,
                                                       String traceId) {
        return ResponseEntity.status(status).body(body(status.value(), A2aRpcErrors.rpcCode(code, null), code,
                message, traceId));
    }

    /**
     * The body of a refusal answered here, in the request's binding and version. A {@code POST} to the plane is
     * a JSON-RPC call, so it gets a JSON-RPC error response; anything else (the Agent Card {@code GET}, a method no
     * route takes) is plain HTTP and gets {@link A2aRpcErrors#httpError}.
     */
    static Map<String, Object> body(int status, int rpcCode, String code, String message, String traceId) {
        return body(status, rpcCode, code, message, traceId, null);
    }

    /**
     * {@link #body(int, int, String, String, String)} with the refusal's detail (a delegation chain's
     * {@code reason}) in the JSON-RPC error's {@code data}. A plain-HTTP answer carries none.
     */
    static Map<String, Object> body(int status, int rpcCode, String code, String message, String traceId,
                                    Map<String, ?> extra) {
        String version = callerVersion();
        if ("POST".equals(currentMethod())) {
            return A2aRpcErrors.response(null, A2aRpcErrors.error(version, rpcCode, code, message, traceId, extra));
        }
        return A2aRpcErrors.httpError(version, status, code, message, traceId);
    }

    /**
     * The version {@link A2aVersionFilter} resolved for the current request. On a path it does not check, the Agent
     * Card's, the version the caller named in the header or parameter shapes the error; 0.3 when it named none.
     */
    static String callerVersion() {
        if (!(currentRequest() instanceof jakarta.servlet.http.HttpServletRequest r)) {
            return com.dvarahq.a2a.core.A2aProtocolVersions.DEFAULT;
        }
        if (r.getAttribute(A2aVersionFilter.ATTR_VERSION) instanceof String resolved) {
            return resolved;
        }
        String named = r.getHeader(com.dvarahq.a2a.core.A2aProtocolVersions.HEADER);
        if (named == null || named.isBlank()) {
            named = A2aVersionFilter.queryParameter(r.getQueryString());
        }
        return named == null || named.isBlank() ? com.dvarahq.a2a.core.A2aProtocolVersions.DEFAULT : named.trim();
    }

    private static String currentMethod() {
        return currentRequest() instanceof jakarta.servlet.http.HttpServletRequest r ? r.getMethod() : null;
    }

    /** Read from the request context, not a parameter: an {@code HttpServletRequest} parameter stopped it. */
    private static jakarta.servlet.http.HttpServletRequest currentRequest() {
        return org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
                instanceof org.springframework.web.context.request.ServletRequestAttributes attributes
                ? attributes.getRequest() : null;
    }

    /**
     * The code this refusal's body carries, for the plane's access log and {@code a2a_requests_total}. Without
     * it a 400, 405 or 415 answered here was counted as {@code error_code="none"}. Read from the request context, as
     * {@link A2aGatewayExceptionAdvice} does: an {@code HttpServletRequest} parameter is what stopped this advice being
     * invoked.
     */
    static void noteErrorCode(String code) {
        if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes() instanceof
                org.springframework.web.context.request.RequestAttributes attributes) {
            attributes.setAttribute(A2aAccessLogFilter.ATTR_ERROR_CODE, code,
                    org.springframework.web.context.request.RequestAttributes.SCOPE_REQUEST);
        }
    }

    /** The status comes from the plane's one table, {@link A2aRpcErrors#httpStatus}. */
    static HttpStatus mapStatus(String code) {
        return HttpStatus.valueOf(A2aRpcErrors.httpStatus(code));
    }

    static String ensureA2aPrefix(String code) {
        if (code == null) return "a2a_unknown_error";
        if (code.toLowerCase(java.util.Locale.ROOT).startsWith("a2a_")) return code;
        return "a2a_" + code;
    }
    /**
     * The path that failed to resolve, taken from the exception rather than the request.
     *
     * <p>Injecting {@code HttpServletRequest} into an {@code @ExceptionHandler} made the advice stop
     * being invoked at all. This is also the better source: the path Spring could not route, rather
     * than whatever the current request happens to be.</p>
     *
     * <p>{@code getResourcePath()} has <b>no leading slash</b>, so it is normalised — without that
     * every prefix comparison fails and every 404 falls through to the neutral envelope, which looks
     * like the feature working while it silently does nothing for the paths it exists for.</p>
     *
     * <p>Duplicated across the three handlers on purpose, for now: they live in three modules that
     * do not depend on one another, and a later change may collapse them into one process where this becomes a
     * single copy. Putting it in {@code dvara-gateway-core} would give that module a Spring MVC dependency
     * it does not have.</p>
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
