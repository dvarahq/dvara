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

import com.dvarahq.core.exception.GatewayException;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Locale;
import java.util.Map;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Maps a {@link GatewayException} thrown by the A2A plane to its documented status.
 *
 * <p>The A2A twin of {@code McpGatewayExceptionAdvice} — see that class for the full account of
 * In short: put three unscoped {@code @RestControllerAdvice} beans in one
 * process, whichever one Spring picked answered every plane's {@code GatewayException}, and the LLM
 * handler's default is {@code 502 provider_error}.
 *
 * <p>The A2A plane was not caught misbehaving in the manual pass — its codes were exercised through
 * paths that return rather than throw, so {@code A2A_AGENT_NOT_FOUND} correctly answered 404. It is
 * scoped anyway: it shares the exact wiring that made the MCP plane wrong, and leaving one plane
 * relying on registration order would be relying on luck.
 *
 * <p>Scoping lives here rather than on {@link A2aExceptionHandler} because that class also answers
 * not-found for paths that matched no controller, and a {@code basePackages}-scoped advice is never
 * consulted for those.
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(basePackages = "com.dvarahq.a2a.server")
public class A2aGatewayExceptionAdvice {

    /** The HTTP status of a JSON-RPC error: 200 unless the setting restores the refusal's own. */
    private com.dvarahq.a2a.core.A2aRpcErrorStatus rpcErrorStatus = com.dvarahq.a2a.core.A2aRpcErrorStatus.DEFAULT;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRpcErrorStatus(com.dvarahq.a2a.core.A2aRpcErrorStatus rpcErrorStatus) {
        this.rpcErrorStatus = com.dvarahq.a2a.core.A2aRpcErrorStatus.orDefault(rpcErrorStatus);
    }

    @ExceptionHandler(GatewayException.class)
    public ResponseEntity<Map<String, Object>> handleGatewayException(GatewayException ex,
                                                                      HttpServletResponse response) {
        String traceId = response.getHeader(A2aTraceIdFilter.HEADER);
        HttpStatus status = A2aExceptionHandler.mapStatus(ex.getCode());
        String errorCode = A2aExceptionHandler.ensureA2aPrefix(ex.getCode()).toLowerCase(Locale.ROOT);
        // For the plane's access log and request metric.
        A2aExceptionHandler.noteErrorCode(errorCode);

        // A JSON-RPC error response for a JSON-RPC call, at the caller's version, from the plane's one table.
        Map<String, Object> body = A2aExceptionHandler.body(status.value(),
                com.dvarahq.a2a.core.A2aRpcErrors.rpcCode(ex.getCode(), null), errorCode, ex.getMessage(),
                traceId, ex.getDetails());
        // 200 for a JSON-RPC error by default; a plain-HTTP answer keeps the status.
        return ResponseEntity.status(A2aExceptionHandler.answerStatus(status.value(), body, rpcErrorStatus))
                .body(body);
    }
}
