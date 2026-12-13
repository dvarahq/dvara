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
package com.dvarahq.gateway.core.session;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Records that a session kill took hold on a plane of this gateway.
 *
 * <p>The first refusal of a session on a plane writes one {@code SESSION_KILL_ENFORCED} audit event: the plane,
 * the session, this gateway and where the kill came from. That is the evidence a kill reached the pod. Later
 * refusals are recorded as every refusal is (the response audit event on {@code /v1}, the rejected-request record
 * on MCP, the hop row on A2A), so an agent retrying in a loop does not flood the audit chain. Every refusal counts
 * on {@code dvara_session_kill_enforced_total{plane,source}}.
 *
 * <p>Never throws: recording a refusal must not change it.
 */
public final class SessionKillEnforcement {

    private static final Logger log = LoggerFactory.getLogger(SessionKillEnforcement.class);

    public static final String EVENT_TYPE = "SESSION_KILL_ENFORCED";
    static final String METRIC = "dvara_session_kill_enforced_total";
    static final String RELAY_METRIC = "dvara_session_kill_relay_seconds";
    /** Sessions already reported, per plane. Past this many the set starts again; a repeat event is harmless. */
    static final int REPORTED_CAP = 100_000;

    /** The plane a refusal was made on. */
    public enum Plane {
        LLM, MCP, A2A;

        public String tag() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private final AuditWriter audit;
    private final MeterRegistry registry;
    private final String pod;
    private final Set<String> reported = ConcurrentHashMap.newKeySet();

    /**
     * @param audit    null where no audit writer is registered: then only the metric counts
     * @param registry null where there is no meter registry
     * @param pod      this gateway's name in the event
     */
    public SessionKillEnforcement(AuditWriter audit, MeterRegistry registry, String pod) {
        this.audit = audit;
        this.registry = registry;
        this.pod = pod == null || pod.isBlank() ? "unknown" : pod;
    }

    /** One refusal of a killed session on a plane. */
    public void enforced(Plane plane, String workspaceId, String sessionId, SessionKillIndex.Kill kill) {
        String source = kill == null ? "tracker" : kill.source().tag();
        try {
            if (registry != null) {
                Counter.builder(METRIC)
                        .description("Calls refused because their agent session was killed")
                        .tag("plane", plane.tag())
                        .tag("source", source)
                        .register(registry)
                        .increment();
            }
            if (reported.size() >= REPORTED_CAP) {
                reported.clear();
            }
            if (!reported.add(plane.name() + '|' + SessionKey.of(workspaceId, sessionId))) {
                return;
            }
            if (registry != null && kill != null && kill.source() == SessionKillIndex.Source.RELAY
                    && kill.killedAtMillis() > 0) {
                io.micrometer.core.instrument.Timer.builder(RELAY_METRIC)
                        .description("From a kill on another gateway to its first refusal here, relayed kills only")
                        .tag("plane", plane.tag())
                        .register(registry)
                        .record(java.time.Duration.ofMillis(
                                Math.max(0, System.currentTimeMillis() - kill.killedAtMillis())));
            }
            if (audit == null) {
                return;
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("plane", plane.tag());
            payload.put("session_id", sessionId);
            payload.put("pod", pod);
            payload.put("source", source);
            if (kill != null && kill.killedAtMillis() > 0) {
                payload.put("enforced_after_ms", Math.max(0, System.currentTimeMillis() - kill.killedAtMillis()));
            }
            audit.write(AuditEvent.forWorkspace(workspaceId, EVENT_TYPE, payload));
        } catch (RuntimeException e) {
            log.warn("Could not record the refusal of killed session {} on the {} plane: {}", sessionId,
                    plane.tag(), e.toString());
        }
    }

    /** This gateway's name: the pod's host name where the platform sets one. */
    public static String podName() {
        String host = System.getenv("HOSTNAME");
        if (host != null && !host.isBlank()) {
            return host;
        }
        try {
            return java.net.InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "unknown";
        }
    }
}
