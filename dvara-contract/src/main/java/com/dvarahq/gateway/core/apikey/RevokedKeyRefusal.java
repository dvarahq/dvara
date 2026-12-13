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
package com.dvarahq.gateway.core.apikey;

import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Records a request the MCP or A2A plane refused because its API key is revoked.
 *
 * <p>A key is revoked in the control plane, and a gateway learns it from the bundle or, faster, from the revocation
 * list. On {@code /v1} such a refusal is recorded as {@code GATEWAY_RESPONSE} with {@code error_code}
 * {@code api_key_revoked}. On {@code /mcp} and {@code /a2a} it was recorded nowhere, so someone still using a
 * revoked key on those planes left no trace. One event, {@code API_KEY_REVOKED_BLOCK}, in the key's workspace,
 * like {@code WORKSPACE_SUSPENDED_BLOCK} for a suspended workspace. The key itself is never recorded: its id
 * and the prefix the control plane shows are enough to find it.
 *
 * <p>Best effort: the {@code 401} is the contract, and a failed write does not change it.
 */
public final class RevokedKeyRefusal {

    /** The event written for each refused request. */
    public static final String EVENT = "API_KEY_REVOKED_BLOCK";

    private static final Logger log = LoggerFactory.getLogger(RevokedKeyRefusal.class);

    private RevokedKeyRefusal() {
    }

    /**
     * @param plane {@code mcp} or {@code a2a}
     * @param code  the code the caller was answered with, such as {@code MCP_AUTH_REVOKED}
     */
    public static void record(AuditWriter auditWriter, String plane, String code, ApiKey key) {
        if (auditWriter == null || key == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("plane", plane);
            payload.put("error_code", code);
            if (key.getId() != null) {
                payload.put("key_id", key.getId());
            }
            if (key.getKeyPrefix() != null) {
                payload.put("key_prefix", key.getKeyPrefix());
            }
            if (key.getStatus() != null) {
                payload.put("key_status", key.getStatus().name());
            }
            auditWriter.write(AuditEvent.forWorkspace(key.getWorkspaceId(), EVENT, payload));
        } catch (Exception e) {
            log.warn("Failed to write {} audit event: {}", EVENT, e.getMessage());
        }
    }
}
