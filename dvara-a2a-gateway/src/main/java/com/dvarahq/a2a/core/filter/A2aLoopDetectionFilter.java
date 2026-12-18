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
package com.dvarahq.a2a.core.filter;

import com.dvarahq.a2a.core.audit.A2aAuditEvents;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aLoopDetectionResult;
import com.dvarahq.gateway.core.a2a.A2aLoopDetector;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aSessionTracker;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.id.Ids;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A2A filter (order 525) that detects runaway delegation chains. On detection it kills
 * the session (so subsequent hops are blocked) and rejects the hop with
 * {@code A2A_LOOP_DETECTED} (429). A session over the hop rate is refused with
 * {@code A2A_SESSION_RATE_LIMITED} (429) and not killed. Mirrors the MCP plane's loop detection filter, which is
 * not in this repository, and records the
 * tamper-evident {@code A2A_LOOP_DETECTED} audit event.
 */
public class A2aLoopDetectionFilter implements A2aFilter {

    private static final Logger log = LoggerFactory.getLogger(A2aLoopDetectionFilter.class);

    private final A2aLoopDetector loopDetector;
    private final A2aSessionTracker sessionTracker;
    private final A2aAuditWriter auditWriter;

    public A2aLoopDetectionFilter(A2aLoopDetector loopDetector, A2aSessionTracker sessionTracker,
                                  A2aAuditWriter auditWriter) {
        this.loopDetector = loopDetector;
        this.sessionTracker = sessionTracker;
        this.auditWriter = auditWriter;
    }

    @Override
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        A2aLoopDetectionResult result = loopDetector.evaluate(request);
        if (isRateLimit(result)) {
            // Too many hops a minute is overload, not a loop: refused with its own code, and the session goes on.
            log.warn("A2A session hop rate exceeded: session={} message={}", request.getSessionId(), result.message());
            throw new GatewayException(RATE_LIMITED, result.message());
        }
        if (result.loopDetected()) {
            log.warn("A2A loop detected: type={} session={} message={}",
                    result.loopType(), request.getSessionId(), result.message());
            // Ended only where auto-kill applies to the hop's key or workspace, as on the MCP plane.
            boolean kill = request.getSessionId() != null && loopDetector.killsSession(request, result);
            if (kill) {
                sessionTracker.killSession(request.getWorkspaceId(), request.getSessionId());
            }
            emit(request, result, kill);
            throw new GatewayException("A2A_LOOP_DETECTED", result.message());
        }
        return chain.doFilter(request);
    }

    /**
     * The session's hops went over the rate rule (60 a minute). 429 without a kill: the session may go on once
     * its rate drops. Before, it was refused as {@code A2A_LOOP_DETECTED} and the session was killed.
     */
    public static final String RATE_LIMITED = "A2A_SESSION_RATE_LIMITED";

    /** A rate verdict from the loop detector: overload, not a loop. */
    public static boolean isRateLimit(A2aLoopDetectionResult result) {
        return result.loopDetected() && "rate".equals(result.loopType());
    }

    /** Best-effort {@code A2A_LOOP_DETECTED} audit — a failure here must never disturb the hop. */
    private void emit(A2aRequest request, A2aLoopDetectionResult result, boolean sessionKilled) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("loop_type", result.loopType());
            payload.put("message", result.message());
            payload.put("source_agent_id", request.getSourceAgentId());
            payload.put("target_agent_id", request.getTargetAgentId());
            payload.put("session_id", request.getSessionId());
            payload.put("trace_id", request.getTraceId());
            payload.put("session_killed", sessionKilled);
            if (request.getApiKeyId() != null) {
                payload.put("api_key_id", request.getApiKeyId());
            }
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(),
                    request.getWorkspaceId(), A2aAuditEvents.LOOP_DETECTED, payload));
        } catch (Exception e) {
            log.warn("Failed to write A2A_LOOP_DETECTED audit event: {}", e.getMessage());
        }
    }

    @Override
    public int order() {
        return 525;
    }
}
