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
package com.dvarahq.a2a.core.extension;

import com.dvarahq.a2a.core.A2aErrors;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.id.Ids;
import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aExtensionAllowList;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Decides which A2A extensions are in use on a hop, and keeps everything else out. See
 * {@code docs/adr/A2A-EXTENSIONS-GOVERNANCE.md}.
 *
 * <p>An extension is <b>active</b> on a hop only when three agree: the caller asked for it in {@code A2A-Extensions},
 * the workspace allows it ({@value A2aExtensionAllowList#KEY}, else the fleet default {@code a2a.extensions.allowed},
 * empty by default), and the peer's Agent Card declares it. Only the active ones are sent to the peer. Each one asked
 * for and not activated is written as {@value #DENIED_EVENT}; the hop goes on without it, which is what the spec asks
 * of an agent that does not support an extension.</p>
 *
 * <p>A peer whose card marks an extension {@code required} that is not active is refused before anything is sent:
 * {@value #NOT_ALLOWED_CODE} (403) when the workspace does not allow it, so the peer cannot be reached from this
 * workspace; {@value #SUPPORT_REQUIRED_CODE} ({@code ExtensionSupportRequiredError}, -32008) when it is allowed and
 * the caller did not ask for it.</p>
 *
 * <p>The {@code extensions} URI list on a message or an artifact names extensions whose data the object carries. A URI
 * that is not active is removed, both ways, and written as {@value #STRIPPED_EVENT}. Both events are written at most
 * once a day per workspace, agent, URI and reason on each pod, with one WARN line each time.</p>
 */
public class A2aExtensionGovernor {

    private static final Logger log = LoggerFactory.getLogger(A2aExtensionGovernor.class);

    /** A caller asked for an extension that was not activated. */
    public static final String DENIED_EVENT = "A2A_EXTENSION_DENIED";
    /** An extension URI was removed from a message's or an artifact's {@code extensions} list. */
    public static final String STRIPPED_EVENT = "A2A_EXTENSION_STRIPPED";
    /** The peer requires an extension the workspace does not allow: the peer cannot be reached from it. */
    public static final String NOT_ALLOWED_CODE = "A2A_EXTENSION_NOT_ALLOWED";
    /** The peer requires an allowed extension the caller did not ask for (the spec's ExtensionSupportRequiredError). */
    public static final String SUPPORT_REQUIRED_CODE = "A2A_EXTENSION_SUPPORT_REQUIRED";

    /** Why an extension asked for was not activated. */
    public static final String REASON_INVALID_URI = "invalid_uri";
    public static final String REASON_NOT_ALLOWED = "not_allowed";
    public static final String REASON_NOT_DECLARED = "not_declared_by_peer";
    /** Why a URI was removed from an {@code extensions} list. */
    public static final String REASON_NOT_ACTIVE = "not_active";

    static final Duration RECORD_EVERY = Duration.ofHours(24);
    private static final int MAX_REMEMBERED = 10_000;

    private final A2aExtensionAllowList fleetDefault;
    private final WorkspaceRepository workspaces;
    private final A2aAuditWriter auditWriter;
    private final Function<A2aAgent, List<A2aExtensions.Declared>> declared;
    private final Clock clock;
    private final Map<String, Instant> lastRecorded = new ConcurrentHashMap<>();

    /**
     * @param fleetDefault the allow-list for a workspace without its own
     * @param workspaces   where a workspace's own list is read; null uses the fleet default for all
     * @param auditWriter  where denials and removals are recorded; null logs them only
     * @param declared     the extensions an agent's Agent Card declares; null when no card can be read
     */
    public A2aExtensionGovernor(A2aExtensionAllowList fleetDefault, WorkspaceRepository workspaces,
                                A2aAuditWriter auditWriter, Function<A2aAgent, List<A2aExtensions.Declared>> declared,
                                Clock clock) {
        this.fleetDefault = fleetDefault != null ? fleetDefault : A2aExtensionAllowList.NONE;
        this.workspaces = workspaces;
        this.auditWriter = auditWriter;
        this.declared = declared != null ? declared : a -> List.of();
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /**
     * Decides the hop's extensions, after its agent is resolved and before anything is sent. Sets
     * {@link A2aRequest#getActiveExtensions()}, removes from the params every {@code extensions} URI that is not
     * active, and returns the refusal when the peer requires an extension that is not active.
     */
    public Optional<A2aResponse> negotiate(A2aRequest request) {
        A2aAgent agent = request.getResolvedAgent();
        List<A2aExtensions.Declared> offered = declaredBy(agent);
        Set<String> offeredUris = offered.stream().map(A2aExtensions.Declared::uri).collect(Collectors.toSet());
        A2aExtensionAllowList allowList = allowListFor(request.getWorkspaceId());

        List<String> active = new ArrayList<>();
        List<String> requested = request.getRequestedExtensions() != null ? request.getRequestedExtensions() : List.of();
        for (String uri : requested) {
            String reason = !A2aExtensionAllowList.isExtensionUri(uri) ? REASON_INVALID_URI
                    : !allowList.allows(uri) ? REASON_NOT_ALLOWED
                    : !offeredUris.contains(uri) ? REASON_NOT_DECLARED : null;
            if (reason == null) {
                active.add(uri);
            } else {
                record(DENIED_EVENT, request, uri, reason, null);
            }
        }
        request.setActiveExtensions(List.copyOf(active));

        for (A2aExtensions.Declared d : offered) {
            if (!d.required() || active.contains(d.uri())) {
                continue;
            }
            String agentId = request.getTargetAgentId();
            if (!allowList.allows(d.uri())) {
                log.warn("A2A hop refused: agent={} requires extension {} which workspace {} does not allow "
                        + "trace_id={}", agentId, d.uri(), request.getWorkspaceId(), request.getTraceId());
                return Optional.of(A2aErrors.error(403, NOT_ALLOWED_CODE, "Agent '" + agentId + "' requires the A2A "
                        + "extension " + d.uri() + ", which this workspace does not allow, so the agent cannot be "
                        + "reached from it. An operator can allow it in the workspace setting "
                        + A2aExtensionAllowList.KEY + "."));
            }
            log.warn("A2A hop refused: agent={} requires extension {} and the caller did not ask for it trace_id={}",
                    agentId, d.uri(), request.getTraceId());
            return Optional.of(A2aErrors.error(400, SUPPORT_REQUIRED_CODE, "Agent '" + agentId + "' requires the A2A "
                    + "extension " + d.uri() + ". Ask for it in the " + A2aExtensions.HEADER + " header."));
        }

        for (String uri : A2aExtensions.strip(request.getParams(), active)) {
            record(STRIPPED_EVENT, request, uri, REASON_NOT_ACTIVE, "request");
        }
        return Optional.empty();
    }

    /**
     * Removes, from a peer's answer in the internal form, every {@code extensions} URI that is not active on the hop.
     * Does nothing when the hop was never negotiated.
     */
    public void stripAnswer(A2aRequest request, Map<String, Object> body) {
        if (request.getActiveExtensions() == null || body == null) {
            return;
        }
        for (String uri : A2aExtensions.strip(body, request.getActiveExtensions())) {
            record(STRIPPED_EVENT, request, uri, REASON_NOT_ACTIVE, "response");
        }
    }

    /** The same for each event of a stream, before any other guard reads it. */
    public Iterator<A2aStreamEvent> guard(A2aRequest request, Iterator<A2aStreamEvent> events) {
        if (request.getActiveExtensions() == null || events == null) {
            return events;
        }
        // It passes on why the peer's stream failed, as every wrapper does: without it a peer that refused the
        // stream at once was not seen as one when the caller asked for an extension.
        final class Stripped implements Iterator<A2aStreamEvent>, com.dvarahq.a2a.core.streaming.A2aUpstreamOutcome {
            @Override
            public boolean hasNext() {
                return events.hasNext();
            }

            @Override
            public A2aStreamEvent next() {
                A2aStreamEvent ev = events.next();
                String stripped = stripEvent(request, ev.data());
                return stripped == null ? ev : new A2aStreamEvent(stripped, ev.finishReason(), ev.done());
            }

            @Override
            public String failureCode() {
                return com.dvarahq.a2a.core.streaming.A2aUpstreamOutcome.of(events);
            }
        }
        return new Stripped();
    }

    /** The event's JSON with the URIs removed, or null when it is unchanged or not a JSON object. */
    @SuppressWarnings("unchecked")
    String stripEvent(A2aRequest request, String data) {
        if (data == null || data.isBlank() || data.strip().charAt(0) != '{') {
            return null;
        }
        Map<String, Object> event;
        try {
            event = JsonMapper.instance().readValue(data, Map.class);
        } catch (Exception e) {
            return null;   // not ours to read: the wire reader already passed or refused it
        }
        List<String> removed = A2aExtensions.strip(event, request.getActiveExtensions());
        if (removed.isEmpty()) {
            return null;
        }
        for (String uri : removed) {
            record(STRIPPED_EVENT, request, uri, REASON_NOT_ACTIVE, "response");
        }
        try {
            return JsonMapper.instance().writeValueAsString(event);
        } catch (Exception e) {
            throw new IllegalStateException("A stream event could not be written", e);
        }
    }

    /**
     * The card served to a caller in the workspace: the peer's, with {@code capabilities.extensions} kept to the
     * extensions the workspace allows, so a caller is never told of one the gateway will not pass. A copy; the peer's
     * card is not changed.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> servedCard(String workspaceId, Map<String, Object> card) {
        if (card == null || !(card.get("capabilities") instanceof Map<?, ?> caps)
                || !(caps.get("extensions") instanceof List<?> listed)) {
            return card;
        }
        A2aExtensionAllowList allowList = allowListFor(workspaceId);
        List<Object> kept = new ArrayList<>();
        for (Object o : listed) {
            if (o instanceof Map<?, ?> m && m.get("uri") instanceof String uri && allowList.allows(uri)) {
                kept.add(o);
            }
        }
        Map<String, Object> capabilities = new LinkedHashMap<>((Map<String, Object>) caps);
        if (kept.isEmpty()) {
            capabilities.remove("extensions");
        } else {
            capabilities.put("extensions", kept);
        }
        Map<String, Object> out = new LinkedHashMap<>(card);
        out.put("capabilities", capabilities);
        return out;
    }

    /** The workspace's list when it sets one; the fleet default otherwise; nothing when it cannot be read. */
    public A2aExtensionAllowList allowListFor(String workspaceId) {
        if (workspaces == null || workspaceId == null) {
            return fleetDefault;
        }
        try {
            Map<String, Object> settings = workspaces.findById(workspaceId)
                    .map(Workspace::governanceSettings).orElse(null);
            if (settings != null && settings.containsKey(A2aExtensionAllowList.KEY)) {
                return A2aExtensionAllowList.parse(settings.get(A2aExtensionAllowList.KEY));
            }
            return fleetDefault;
        } catch (RuntimeException ex) {
            // Denying is the safe direction: the caller loses the extension, and a peer that requires one is refused.
            log.warn("Could not read the A2A extension allow-list of workspace {}, allowing none: {}",
                    workspaceId, ex.toString());
            return A2aExtensionAllowList.NONE;
        }
    }

    private List<A2aExtensions.Declared> declaredBy(A2aAgent agent) {
        if (agent == null) {
            return List.of();
        }
        try {
            List<A2aExtensions.Declared> d = declared.apply(agent);
            return d != null ? d : List.of();
        } catch (RuntimeException ex) {
            // No card: nothing is declared, so nothing is activated and nothing is required.
            log.warn("Could not read the extensions agent {} declares: {}", agent.getAgentId(), ex.toString());
            return List.of();
        }
    }

    private void record(String event, A2aRequest request, String uri, String reason, String direction) {
        String clean = A2aExtensionAllowList.echo(uri);
        if (!due(String.join("|", event, String.valueOf(request.getWorkspaceId()),
                String.valueOf(request.getTargetAgentId()), clean, reason, String.valueOf(direction)))) {
            return;
        }
        log.warn("A2A extension {} {} on agent {} in workspace {}: {}{}", clean,
                DENIED_EVENT.equals(event) ? "not activated" : "removed from an extensions list",
                request.getTargetAgentId(), request.getWorkspaceId(), reason,
                direction != null ? " (" + direction + ")" : "");
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("target_agent_id", request.getTargetAgentId());
            payload.put("operation", request.getOperation());
            payload.put("extension_uri", clean);
            payload.put("reason", reason);
            if (direction != null) {
                payload.put("direction", direction);
            }
            if (request.getActiveExtensions() != null) {
                payload.put("extensions_active", List.copyOf(request.getActiveExtensions()));
            }
            if (request.getTraceId() != null) {
                payload.put("trace_id", request.getTraceId());
            }
            auditWriter.write(new AuditEvent(Ids.newId(), clock.instant(), request.getWorkspaceId(), event, payload));
        } catch (Exception ex) {
            log.warn("Failed to write {} audit event: {}", event, ex.getMessage());
        }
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
}
