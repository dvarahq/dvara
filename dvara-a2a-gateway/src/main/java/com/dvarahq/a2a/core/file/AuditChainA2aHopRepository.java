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
package com.dvarahq.a2a.core.file;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.a2a.A2aHopRecord;
import com.dvarahq.gateway.core.a2a.A2aHopRepository;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The hop records of a gateway that runs alone, written to its audit record as {@value #EVENT} events: the
 * file audit chain on an open build, so each record is chained and checked with the rest.
 *
 * <p>Write only. The record is read from the audit file, not through this class: every find returns nothing.
 */
public class AuditChainA2aHopRepository implements A2aHopRepository {

    /** The audit event each hop record is written as. */
    public static final String EVENT = "A2A_HOP";

    private final AuditWriter auditWriter;

    public AuditChainA2aHopRepository(AuditWriter auditWriter) {
        this.auditWriter = auditWriter;
    }

    @Override
    public void save(A2aHopRecord record) {
        Map<String, Object> payload = new LinkedHashMap<>();
        put(payload, "hop_id", record.getId());
        put(payload, "session_id", record.getSessionId());
        put(payload, "context_id", record.getContextId());
        put(payload, "trace_id", record.getTraceId());
        put(payload, "source_agent_id", record.getSourceAgentId());
        put(payload, "target_agent_id", record.getTargetAgentId());
        put(payload, "skill", record.getSkill());
        put(payload, "operation", record.getOperation());
        put(payload, "principal", record.getPrincipal());
        put(payload, "api_key_id", record.getApiKeyId());
        put(payload, "auth_mode", record.getAuthMode());
        put(payload, "auth_scheme", record.getAuthScheme());
        put(payload, "policy_decision", record.getPolicyDecision());
        payload.put("http_status", record.getHttpStatus());
        payload.put("latency_ms", record.getLatencyMs());
        payload.put("response_bytes", record.getResponseBytes());
        payload.put("is_error", record.isError());
        put(payload, "error_code", record.getErrorCode());
        payload.put("pii_in_request", record.isPiiInRequest());
        payload.put("pii_in_response", record.isPiiInResponse());
        payload.put("refused_before_peer", record.isRefusedBeforePeer());
        put(payload, "peer_a2a_version", record.getPeerA2aVersion());
        put(payload, "delegation_mode", record.getDelegationMode());
        if (record.getTags() != null && !record.getTags().isEmpty()) {
            payload.put("tags", Map.copyOf(record.getTags()));
        }
        Instant at = record.getTimestamp() == null ? Instant.now() : record.getTimestamp();
        auditWriter.write(new AuditEvent(Ids.newId(), at, record.getWorkspaceId(), EVENT, payload));
    }

    private static void put(Map<String, Object> payload, String key, Object value) {
        if (value != null) {
            payload.put(key, value);
        }
    }

    @Override
    public List<A2aHopRecord> findAll() {
        return List.of();
    }

    @Override
    public List<A2aHopRecord> findByWorkspaceId(String workspaceId) {
        return List.of();
    }

    @Override
    public List<A2aHopRecord> findBySessionId(String sessionId) {
        return List.of();
    }
}
