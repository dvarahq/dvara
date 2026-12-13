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
 * Records a request the MCP or A2A plane refused because its API key has expired.
 *
 * <p>On {@code /v1} the refusal is recorded as {@code GATEWAY_RESPONSE} with {@code error_code}
 * {@code api_key_expired}. MCP and A2A record a revoked key as {@code API_KEY_REVOKED_BLOCK}
 * ({@link RevokedKeyRefusal}); an expired key is not revoked, so it gets its own event,
 * {@code API_KEY_EXPIRED_BLOCK}, in the key's workspace, with the same fields and the expiry time. The key
 * itself is never recorded.
 *
 * <p>Best effort: the {@code 401} is the contract, and a failed write does not change it.
 */
public final class ExpiredKeyRefusal {

    /** The event written for each refused request. */
    public static final String EVENT = "API_KEY_EXPIRED_BLOCK";

    private static final Logger log = LoggerFactory.getLogger(ExpiredKeyRefusal.class);

    private ExpiredKeyRefusal() {
    }

    /**
     * @param plane {@code mcp} or {@code a2a}
     * @param code  the code the caller was answered with, such as {@code MCP_AUTH_EXPIRED}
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
            if (key.getExpiresAt() != null) {
                payload.put("expires_at", key.getExpiresAt().toString());
            }
            auditWriter.write(AuditEvent.forWorkspace(key.getWorkspaceId(), EVENT, payload));
        } catch (Exception e) {
            log.warn("Failed to write {} audit event: {}", EVENT, e.getMessage());
        }
    }
}
