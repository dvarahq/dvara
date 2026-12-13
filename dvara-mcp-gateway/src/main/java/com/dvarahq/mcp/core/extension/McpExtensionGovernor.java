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
package com.dvarahq.mcp.core.extension;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.id.Ids;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.policy.PolicyContext;
import com.dvarahq.core.policy.PolicyDecision;
import com.dvarahq.core.policy.PolicyEngine;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Negotiates the MCP extensions a client declares, per workspace. MCP 2026-07-28 makes extensions opt-in on
 * both sides: a client declares the ones it supports, and an extension is in use only when the server declares it
 * too. So the gateway's answer is the grant.
 *
 * <p>An extension is granted when the workspace's allow-list allows it and the gateway can serve or relay it (
 * a relayed one only on a 2026-07-28 request, and on an answer for the workspace only when one of its servers
 * declares it). Everything
 * else is refused: not answered back, logged at WARN and written as {@value #DENIED_EVENT}, at most once per
 * {@link #RECORD_EVERY} per workspace, extension, reason and client on this pod. A refusal never fails the request;
 * the client falls back to core behaviour, which the specification requires of a side whose extension the other
 * does not support.</p>
 *
 * <p>The allow-list is the workspace's {@value #WORKSPACE_KEY} key when it has one, else the fleet default
 * {@code dvara.mcp-gateway.extensions.allowed}. Empty allows nothing. A workspace policy can then deny an allowed
 * extension by name and version ({@link #setPolicyEngine}).</p>
 */
public class McpExtensionGovernor {

    private static final Logger log = LoggerFactory.getLogger(McpExtensionGovernor.class);

    public static final String DENIED_EVENT = "MCP_EXTENSION_DENIED";
    /** The workspace setting that replaces the fleet default; the key lives with its rules in the contract. */
    public static final String WORKSPACE_KEY = McpExtensionAllowList.WORKSPACE_KEY;
    /** An allowed extension the gateway neither implements nor relays. */
    public static final String NOT_SUPPORTED = "not_supported";
    /** A workspace policy denied the extension. */
    public static final String POLICY_DENIED = "policy_denied";
    /** The workspace policy could not be evaluated, so the extension is refused. */
    public static final String POLICY_ERROR = "policy_error";
    /**
     * A relayed extension that none of the workspace's MCP servers declares (on {@code server/discover} or
     * {@code initialize}). A grant would promise data no server sends.
     */
    public static final String NOT_OFFERED = "not_offered";
    /**
     * A relayed extension declared in {@code initialize}. A caller on a handshake revision does not declare
     * its extensions on each request, so the gateway could not declare them to the upstream on each call.
     */
    public static final String REQUIRES_STATELESS = "requires_2026_07_28";
    /** The {@code usage} of a declaration in {@code initialize}. */
    public static final String USAGE_INITIALIZE = "initialize";
    /** The {@code mcp.operation} a policy sees when the gateway decides an extension. */
    public static final String NEGOTIATE_OPERATION = "extensions/negotiate";

    static final Duration RECORD_EVERY = Duration.ofHours(24);
    private static final int MAX_REMEMBERED = 10_000;

    private final McpExtensionAllowList fleetDefault;
    private final WorkspaceRepository workspaces;
    private final AuditWriter auditWriter;
    private final Set<String> served;
    private final Clock clock;
    private final Map<String, Instant> lastRecorded = new ConcurrentHashMap<>();
    private PolicyEngine policyEngine;
    private McpExtensionRelays relays = McpExtensionRelays.NONE;

    /**
     * @param fleetDefault the allow-list for a workspace without its own
     * @param workspaces   where a workspace's own list is read; null uses the fleet default for all
     * @param auditWriter  where refusals are recorded; null logs them only
     * @param served       the extensions this gateway implements or relays. None today: a grant promises
     *                     behaviour, so an extension is only granted once the gateway has it.
     */
    public McpExtensionGovernor(McpExtensionAllowList fleetDefault, WorkspaceRepository workspaces,
                                AuditWriter auditWriter, Set<String> served, Clock clock) {
        this.fleetDefault = fleetDefault != null ? fleetDefault : McpExtensionAllowList.NONE;
        this.workspaces = workspaces;
        this.auditWriter = auditWriter;
        this.served = Set.copyOf(served);
        this.clock = clock;
    }

    /** Who asked, for the record. */
    public record Caller(String workspaceId, String clientName, String clientVersion, String protocolVersion,
                         String usage, String traceId) {
    }

    /**
     * The extensions granted from those declared, keyed by identifier with the client's settings. {@code declared}
     * is the {@code extensions} object of the client's capabilities; anything that is not an object declares none.
     */
    public Map<String, Object> negotiate(Object declared, Caller caller) {
        return negotiate(declared, caller, null);
    }

    /**
     * The same, for an answer that grants on behalf of the workspace's servers ({@code server/discover},
     * {@code initialize}): a relayed extension is granted only when one of them declares it.
     *
     * @param offered the extensions the workspace's servers declare; {@code null} when the answer is for one request
     *                whose upstream decides (the connector then sends only what that upstream declares)
     */
    public Map<String, Object> negotiate(Object declared, Caller caller, Set<String> offered) {
        Map<String, Object> granted = new LinkedHashMap<>();
        if (!(declared instanceof Map<?, ?> map) || map.isEmpty()) {
            return granted;
        }
        McpExtensionAllowList allowList = allowListFor(caller.workspaceId());
        for (Map.Entry<?, ?> e : map.entrySet()) {
            String id = String.valueOf(e.getKey());
            Map<String, Object> settings = settings(e.getValue());
            McpExtensionAllowList.Reason reason = allowList.check(id, settings);
            if (reason != null) {
                deny(id, settings, reason.value(), caller, null);
                continue;
            }
            // The allow-list decides first; a policy can only narrow it.
            PolicyDecision decision = evaluatePolicy(caller.workspaceId(), id, settings);
            if (decision != null && !decision.allowed()) {
                deny(id, settings, decision == POLICY_FAILED ? POLICY_ERROR : POLICY_DENIED, caller,
                        decision == POLICY_FAILED ? null : decision);
            } else if (served.contains(id)) {
                granted.put(id, settings);
            } else if (!relays.relays(id)) {
                deny(id, settings, NOT_SUPPORTED, caller, null);
            } else if (USAGE_INITIALIZE.equals(caller.usage())) {
                deny(id, settings, REQUIRES_STATELESS, caller, null);
            } else if (offered != null && !offered.contains(id)) {
                deny(id, settings, NOT_OFFERED, caller, null);
            } else {
                granted.put(id, settings);
            }
        }
        return granted;
    }

    /** Marks a policy that could not be evaluated; refused like a denial, recorded as {@value #POLICY_ERROR}. */
    private static final PolicyDecision POLICY_FAILED = PolicyDecision.deny("policy evaluation failed");

    /** Null when no policy engine is set; {@link #POLICY_FAILED} when evaluation throws. */
    private PolicyDecision evaluatePolicy(String workspaceId, String id, Map<String, Object> settings) {
        if (policyEngine == null) {
            return null;
        }
        String version = McpExtensionAllowList.versionOf(settings);
        try {
            return policyEngine.evaluate(policyContext(workspaceId, id, version), policyRequest(id, version));
        } catch (RuntimeException ex) {
            // Fail closed, as the tool-call policy filter does: the client loses only the extension.
            log.warn("Policy evaluation failed for MCP extension {} in workspace {}, refusing it: {}",
                    clean(id), workspaceId, ex.toString());
            return POLICY_FAILED;
        }
    }

    /** The workspace's list when it sets one; the fleet default otherwise; nothing when it cannot be read. */
    McpExtensionAllowList allowListFor(String workspaceId) {
        if (workspaces == null || workspaceId == null) {
            return fleetDefault;
        }
        try {
            Map<String, Object> settings = workspaces.findById(workspaceId)
                    .map(Workspace::governanceSettings).orElse(null);
            if (settings != null && settings.containsKey(WORKSPACE_KEY)) {
                return McpExtensionAllowList.parse(settings.get(WORKSPACE_KEY));
            }
            return fleetDefault;
        } catch (RuntimeException ex) {
            // Denying is the safe direction, and it costs the client nothing but the extension.
            log.warn("Could not read the MCP extension allow-list of workspace {}, allowing none: {}",
                    workspaceId, ex.toString());
            return McpExtensionAllowList.NONE;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> settings(Object value) {
        if (value instanceof Map<?, ?> m) {
            Map<String, Object> copy = new LinkedHashMap<>();
            m.forEach((k, v) -> copy.put(String.valueOf(k), v));
            return copy;
        }
        return Map.of();
    }

    private void deny(String id, Map<String, Object> settings, String reason, Caller caller,
                      PolicyDecision decision) {
        String cleanId = clean(id);
        String version = clean(McpExtensionAllowList.versionOf(settings));
        String clientName = clean(caller.clientName());
        String clientVersion = clean(caller.clientVersion());
        if (!due(String.join("|", String.valueOf(caller.workspaceId()), cleanId, String.valueOf(version), reason,
                String.valueOf(clientName), String.valueOf(clientVersion)))) {
            return;
        }
        log.warn("MCP extension {}{} declared by client {} in workspace {} is not granted: {}", cleanId,
                version != null ? " (version " + version + ")" : "", clientName != null ? clientName : "(unnamed)",
                caller.workspaceId(), reason);
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("extension_id", cleanId);
            if (version != null) {
                payload.put("extension_version", version);
            }
            payload.put("reason", reason);
            payload.put("usage", caller.usage());
            if (clientName != null) {
                payload.put("client_name", clientName);
            }
            if (clientVersion != null) {
                payload.put("client_version", clientVersion);
            }
            if (caller.protocolVersion() != null) {
                payload.put("requested_protocol_version", clean(caller.protocolVersion()));
            }
            if (decision != null) {
                if (decision.policyId() != null) {
                    payload.put("policy_id", decision.policyId());
                }
                if (decision.ruleId() != null) {
                    payload.put("rule_id", decision.ruleId());
                }
                if (decision.reason() != null) {
                    payload.put("deny_reason", decision.reason());
                }
            }
            if (caller.traceId() != null) {
                payload.put("trace_id", caller.traceId());
            }
            auditWriter.write(new AuditEvent(Ids.newId(), clock.instant(), caller.workspaceId(), DENIED_EVENT,
                    payload));
        } catch (Exception ex) {
            log.warn("Failed to write {} audit event: {}", DENIED_EVENT, ex.getMessage());
        }
    }

    /** Client-supplied text: no control characters, at most 200 characters. */
    static String clean(String value) {
        if (value == null) {
            return null;
        }
        String c = value.replaceAll("\\p{Cntrl}", "_");
        return c.length() > 200 ? c.substring(0, 200) : c;
    }

    private boolean due(String key) {
        Instant now = clock.instant();
        if (lastRecorded.size() >= MAX_REMEMBERED) {
            lastRecorded.clear();
        }
        boolean[] due = {false};
        lastRecorded.compute(key, (k, last) -> {
            if (last == null || !now.isBefore(last.plus(RECORD_EVERY))) {
                due[0] = true;
                return now;
            }
            return last;
        });
        return due[0];
    }

    /**
     * A workspace policy may narrow what the allow-list allows. Absent, no policy is consulted. Each extension
     * the allow-list allows is evaluated as operation {@value #NEGOTIATE_OPERATION}; a denial refuses it
     * ({@code policy_denied}), and a policy that cannot be evaluated refuses it too ({@code policy_error}).
     */
    public void setPolicyEngine(PolicyEngine policyEngine) {
        this.policyEngine = policyEngine;
    }

    /**
     * The extensions the gateway relays between a caller and an upstream server. One the allow-list and policy
     * allow is granted on a 2026-07-28 request; the connector then declares it to the upstream only when that server
     * declares it too.
     */
    public void setRelays(McpExtensionRelays relays) {
        this.relays = relays != null ? relays : McpExtensionRelays.NONE;
    }

    public McpExtensionRelays relays() {
        return relays;
    }

    /**
     * What a policy sees for one extension: attributes {@code mcp.operation} ({@value #NEGOTIATE_OPERATION}),
     * {@code mcp.extension_id} and {@code mcp.extension_version} ("" when the settings name none).
     */
    public static PolicyContext policyContext(String workspaceId, String id, String version) {
        return new PolicyContext(workspaceId, null, null, policyValues(id, version));
    }

    /** The same values as request metadata, which is where a CEL rule reads them: {@code request.metadata[...]}. */
    public static ChatRequest policyRequest(String id, String version) {
        return ChatRequest.builder().model(null).messages(null).stream(false)
                .metadata(policyValues(id, version)).build();
    }

    private static Map<String, Object> policyValues(String id, String version) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("mcp.operation", NEGOTIATE_OPERATION);
        values.put("mcp.extension_id", id);
        values.put("mcp.extension_version", version != null ? version : "");
        return values;
    }
}
