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
package com.dvarahq.a2a.core;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.id.Ids;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Records a caller credential the A2A plane refused, as {@value #EVENT}. Before, a missing or unknown API key,
 * a refused service token or a scope refusal on {@code /a2a} left only an access-log line, so someone trying bad
 * credentials on this plane was invisible in the audit trail. A revoked or expired key keeps its own event
 * ({@code API_KEY_REVOKED_BLOCK}, {@code API_KEY_EXPIRED_BLOCK}) and is not recorded here too.
 *
 * <p>The event names the caller by identifiers only: the key's id when the key is known, a refused token's
 * {@code jti} and client id when it carries them, else a fingerprint ({@code sha256:} and 12 hex digits). Never the
 * key or the token.
 *
 * <p>The event is in the caller's workspace when the gateway knows it (a scope refusal of a known key or a verified
 * token). Otherwise it is platform-level: a refused token's workspace claim is not trusted, so it attributes nothing.
 *
 * <p><b>A caller retrying the same refusal does not flood the audit chain.</b> As {@code MCP_AUTH_REFUSED} does, one
 * event per caller and reason is written per {@link #WINDOW_MILLIS}; the refusals in between are counted, and the next
 * event carries the count in {@code repeats}.
 *
 * <p>Never throws: recording a refusal must not change it.
 */
public final class A2aAuthRefusals {

    private static final Logger log = LoggerFactory.getLogger(A2aAuthRefusals.class);

    public static final String EVENT = "A2A_AUTH_REFUSED";

    /** No credential was sent. */
    public static final String MISSING = "missing";
    /** An API key the gateway does not know. */
    public static final String UNKNOWN = "unknown";
    /** A service token past its expiry. */
    public static final String EXPIRED = "expired";
    /** A service token issued for another audience. */
    public static final String WRONG_AUDIENCE = "wrong_audience";
    /** A service token that names no workspace. */
    public static final String NO_WORKSPACE = "no_workspace";
    /** A service token from an issuer this gateway does not take service tokens from. */
    public static final String ISSUER_NOT_ACCEPTED = "issuer_not_accepted";
    /** A service token that fails another check (signature, issuer, claims). */
    public static final String INVALID = "invalid";
    /** A known caller whose scopes do not cover the operation. */
    public static final String INSUFFICIENT_SCOPE = "insufficient_scope";
    /** A service token narrowed to other agents ({@code a2a:send:<agent>}). */
    public static final String AGENT_NOT_IN_SCOPE = "agent_not_in_scope";

    /** One event per caller and reason in this long. */
    static final long WINDOW_MILLIS = 60_000;
    /** Callers tracked at once. Past this the map starts again; a repeated event is harmless. */
    static final int TRACKED_CAP = 10_000;

    private final Clock clock;
    private final Map<String, Window> windows = new HashMap<>();
    private volatile AuditWriter audit;

    private static final class Window {
        final long startedAt;
        int suppressed;

        Window(long startedAt) {
            this.startedAt = startedAt;
        }
    }

    public A2aAuthRefusals(AuditWriter audit) {
        this(audit, Clock.systemUTC());
    }

    A2aAuthRefusals(AuditWriter audit, Clock clock) {
        this.audit = audit;
        this.clock = clock;
    }

    public void setAuditWriter(AuditWriter audit) {
        this.audit = audit;
    }

    /**
     * One refusal.
     *
     * @param workspaceId the caller's workspace when known; null records it platform-level
     * @param caller      who called, by identifier: the key id, a token's jti or client id, or a fingerprint; null for
     *                    no credential. One caller's retries are counted together under it.
     * @param payload     the event's payload; {@code reason} must be set. {@code repeats} is added here.
     */
    public void record(String workspaceId, String caller, Map<String, Object> payload) {
        AuditWriter writer = audit;
        if (writer == null || payload == null) {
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
            writer.write(new AuditEvent(Ids.newId(), Instant.ofEpochMilli(now), workspaceId, EVENT, out));
        } catch (RuntimeException e) {
            log.warn("Failed to write {} audit event: {}", EVENT, e.toString());
        }
    }
}
