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
package com.dvarahq.mcp.core.auth;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.id.Ids;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Records an MCP caller refused for its scopes or for a credential type the gateway does not accept, as
 * {@value #EVENT}. Before, only a refused OAuth client ({@code MCP_CLIENT_REFUSED}) left a record, so an agent probing
 * tools it may not call was invisible in the audit trail.
 *
 * <p>The event names the caller by identifiers only: the key's id, the token's issuer, subject and client id. Never
 * the token or the key.
 *
 * <p><b>A caller retrying the same refusal does not flood the audit chain.</b> One event per caller and reason is
 * written per {@link #WINDOW_MILLIS}; the refusals in between are counted, and the next event carries the count in
 * {@code repeats}. A refusal is never recorded twice.
 *
 * <p>Never throws: recording a refusal must not change it.
 */
public final class McpAuthRefusals {

    private static final Logger log = LoggerFactory.getLogger(McpAuthRefusals.class);

    public static final String EVENT = "MCP_AUTH_REFUSED";

    /** One event per caller and reason in this long. */
    static final long WINDOW_MILLIS = 60_000;
    /** Callers tracked at once. Past this the map starts again; a repeated event is harmless. */
    static final int TRACKED_CAP = 10_000;

    private final AuditWriter audit;
    private final Clock clock;
    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    private static final class Window {
        long startedAt;
        int suppressed;

        Window(long startedAt) {
            this.startedAt = startedAt;
        }
    }

    public McpAuthRefusals(AuditWriter audit) {
        this(audit, Clock.systemUTC());
    }

    McpAuthRefusals(AuditWriter audit, Clock clock) {
        this.audit = audit;
        this.clock = clock;
    }

    /**
     * One refusal.
     *
     * @param workspaceId the caller's workspace; a refusal with none is not recorded (nothing to attribute it to)
     * @param caller      key: the key id or the token's issuer and subject, and the client id, so one caller's
     *                    retries are counted together
     * @param payload     the event's payload; {@code reason} must be set. {@code repeats} is added here.
     */
    public void record(String workspaceId, String caller, Map<String, Object> payload) {
        if (audit == null || workspaceId == null || payload == null) {
            return;
        }
        try {
            String key = workspaceId + '|' + caller + '|' + payload.get("reason");
            long now = clock.millis();
            int repeats;
            synchronized (windows) {
                if (windows.size() >= TRACKED_CAP && !windows.containsKey(key)) {
                    windows.clear();
                }
                Window window = windows.get(key);
                if (window != null && now - window.startedAt < WINDOW_MILLIS) {
                    window.suppressed++;
                    return;
                }
                repeats = window != null ? window.suppressed : 0;
                windows.put(key, new Window(now));
            }
            Map<String, Object> out = new LinkedHashMap<>(payload);
            if (repeats > 0) {
                // The same caller was refused for the same reason this many times since the last event.
                out.put("repeats", repeats);
            }
            audit.write(new AuditEvent(Ids.newId(), Instant.ofEpochMilli(now), workspaceId, EVENT, out));
        } catch (RuntimeException e) {
            log.warn("Failed to write {} audit event: {}", EVENT, e.toString());
        }
    }

    /** The payload of a scope refusal, by identifiers only. */
    public static Map<String, Object> scopePayload(McpCaller caller, String operation, String toolName,
                                                   String requiredScope, String surface, String traceId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("reason", "MCP_SCOPE_DENIED");
        payload.put("operation", operation);
        if (toolName != null) {
            payload.put("tool_name", toolName);
        }
        if (requiredScope != null) {
            payload.put("required_scope", requiredScope);
        }
        putCaller(payload, caller);
        payload.put("surface", surface);
        if (traceId != null) {
            payload.put("trace_id", traceId);
        }
        return payload;
    }

    /** The caller's identifiers: auth method, key id, issuer, subject, client. Never a credential. */
    static void putCaller(Map<String, Object> payload, McpCaller caller) {
        payload.put("auth_method", caller.method().value());
        if (caller.apiKeyId() != null) {
            payload.put("api_key_id", caller.apiKeyId());
        }
        if (caller.issuer() != null) {
            payload.put("auth_issuer", caller.issuer());
        }
        if (caller.subject() != null) {
            payload.put("user_id", caller.subject());
        }
        if (caller.client() != null) {
            if (caller.client().clientId() != null) {
                payload.put("client_id", caller.client().clientId());
            }
            payload.put("client_registration", caller.client().registration().value());
        }
    }

    /** The key one caller's retries are counted under. */
    static String callerKey(McpCaller caller) {
        String who = caller.apiKeyId() != null ? caller.apiKeyId() : caller.issuer() + '#' + caller.subject();
        String client = caller.client() != null ? caller.client().clientId() : null;
        return caller.method().value() + ':' + who + '|' + client;
    }
}
