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

import com.dvarahq.core.exception.GatewayException;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Maps a {@link GatewayException} thrown by the MCP plane to its documented status.
 *
 * <p><b>Why this is its own class.</b> Since the three planes were merged into one process,
 * the gateway application hosts three {@code @RestControllerAdvice} beans, two of which declared
 * {@code @ExceptionHandler(GatewayException.class)}. An advice with no selector claims <i>every</i>
 * controller, so Spring chose between them — and {@code GlobalExceptionHandler} won. It knows none
 * of the MCP governance codes, so they fell through to its default:
 *
 * <pre>
 *   } else { status = HttpStatus.BAD_GATEWAY; type = "provider_error"; }
 * </pre>
 *
 * <p>Measured against a live stack: a tool call on a session killed from the control plane returned
 * <b>502 {@code provider_error}</b> where the documented answer is <b>403</b>. Every <i>thrown</i>
 * MCP code was affected — SESSION_KILLED, MCP_APPROVAL_DENIED, MCP_APPROVAL_TIMEOUT,
 * MCP_APPROVAL_UNAVAILABLE, AGENT_LOOP_DETECTED. Codes a filter <i>returns</i> as an
 * {@code errorResponse(...)} never reach an advice and were always right, which is why a spot check
 * of the surface looked healthy: {@code MCP_AUTH_REQUIRED} → 401 and {@code MCP_SERVER_NOT_FOUND} →
 * 404 both behaved.
 *
 * <p><b>Why the handler moved here rather than the whole advice being scoped.</b> The first attempt
 * put {@code basePackages} on {@link McpExceptionHandler} itself and broke its 404 routing: that
 * class also answers {@code NoResourceFoundException} for paths that matched <i>no controller at
 * all</i>, and a package-scoped advice is never consulted for those. So the two concerns are split —
 * path-resolved 404s stay unscoped there, and controller-attached governance errors are scoped here.
 *
 * <p>{@code @Order(HIGHEST_PRECEDENCE)} makes this beat the unscoped
 * {@code GlobalExceptionHandler} for MCP controllers rather than relying on registration order.
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(basePackages = "com.dvarahq.mcp.server")
public class McpGatewayExceptionAdvice {

    @ExceptionHandler(GatewayException.class)
    public ResponseEntity<Map<String, Object>> handleGatewayException(GatewayException ex,
                                                                      HttpServletResponse response) {
        String traceId = response.getHeader(McpTraceIdFilter.HEADER);
        String code = ex.getCode();
        HttpStatus status = McpExceptionHandler.mapStatus(code);
        String errorCode = McpExceptionHandler.ensureMcpPrefix(code).toLowerCase();
        McpExceptionHandler.noteErrorCode(errorCode);

        Map<String, Object> error = new java.util.LinkedHashMap<>();
        error.put("message", ex.getMessage());
        error.put("type", "mcp_error");
        error.put("code", errorCode);
        error.put("trace_id", traceId != null ? traceId : "");
        // The approval a parked or denied call is about.
        if (ex.getDetails() != null && ex.getDetails().get("approval_id") instanceof String id) {
            error.put("approval_id", id);
        }
        return ResponseEntity.status(status).body(Map.of("error", error));
    }
}
