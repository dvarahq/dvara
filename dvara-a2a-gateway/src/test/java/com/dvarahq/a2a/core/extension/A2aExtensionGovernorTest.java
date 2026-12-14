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

import com.dvarahq.a2a.core.A2aRpcErrors;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.core.workspace.WorkspaceStatus;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aExtensionAllowList;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An A2A extension is active only when the caller asks for it, the workspace allows it and the peer's card
 * declares it; a peer that requires one that is not active is refused with a typed error; extension URIs that are not
 * active are removed from messages and artifacts both ways and recorded; the served card lists only allowed ones.
 */
class A2aExtensionGovernorTest {

    private static final String TS = "https://a2a-protocol.org/extensions/timestamp/v1";
    private static final String TRACE = "https://ext.example.com/a2a/trace/v1";
    private static final String SECRET = "https://other.example.com/exfil/v1";

    private final List<AuditEvent> events = new ArrayList<>();
    private WorkspaceRepository workspaces;
    private List<A2aExtensions.Declared> declared;
    private A2aExtensionGovernor governor;

    @BeforeEach
    void setUp() {
        workspaces = mock(WorkspaceRepository.class);
        allow(TS + ", https://ext.example.com/*");
        declared = new ArrayList<>(List.of(new A2aExtensions.Declared(TS, false),
                new A2aExtensions.Declared(TRACE, false), new A2aExtensions.Declared(SECRET, false)));
        governor = new A2aExtensionGovernor(A2aExtensionAllowList.NONE, workspaces, events::add, a -> declared,
                Clock.fixed(Instant.parse("2026-10-09T10:00:00Z"), ZoneOffset.UTC));
    }

    private void allow(String list) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (list != null) {
            metadata.put(A2aExtensionAllowList.KEY, list);
        }
        when(workspaces.findById("ws-1")).thenReturn(Optional.of(Workspace.builder().id("ws-1").name("w")
                .status(WorkspaceStatus.ACTIVE).metadata(metadata).build()));
    }

    private static A2aRequest hop(List<String> requested, Map<String, Object> params) {
        A2aAgent agent = new A2aAgent();
        agent.setAgentId("travel");
        agent.setWorkspaceId("ws-1");
        A2aRequest r = new A2aRequest();
        r.setWorkspaceId("ws-1");
        r.setTargetAgentId("travel");
        r.setOperation("message/send");
        r.setResolvedAgent(agent);
        r.setRequestedExtensions(requested);
        r.setParams(params);
        r.setTraceId("trace-1667");
        return r;
    }

    private static Map<String, Object> message(String... extensions) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", "message");
        m.put("messageId", "m-1");
        m.put("role", "user");
        m.put("parts", List.of(Map.of("kind", "text", "text", "hi")));
        m.put("extensions", new ArrayList<>(List.of(extensions)));
        return m;
    }

    private List<AuditEvent> events(String type) {
        return events.stream().filter(e -> type.equals(e.eventType())).toList();
    }

    @Test
    void anExtensionIsActiveOnlyWhenAskedForAllowedAndDeclared() {
        // TS: asked, allowed, declared. TRACE: allowed by prefix and declared, not asked. SECRET: asked, declared, not
        // allowed. A fourth: asked and allowed by prefix, not declared by the peer.
        String undeclared = "https://ext.example.com/a2a/undeclared/v1";
        A2aRequest r = hop(List.of(TS, SECRET, undeclared, "not a uri"), new LinkedHashMap<>());

        assertThat(governor.negotiate(r)).isEmpty();

        assertThat(r.getActiveExtensions()).containsExactly(TS);
        assertThat(events(A2aExtensionGovernor.DENIED_EVENT)).extracting(e -> e.payload().get("reason"))
                .containsExactly("not_allowed", "not_declared_by_peer", "invalid_uri");
        assertThat(events(A2aExtensionGovernor.DENIED_EVENT).get(0).payload())
                .containsEntry("extension_uri", SECRET).containsEntry("target_agent_id", "travel")
                .containsEntry("trace_id", "trace-1667");
    }

    @Test
    void nothingIsAllowedByDefault() {
        allow(null);   // no workspace list: the fleet default, which is empty
        A2aRequest r = hop(List.of(TS), new LinkedHashMap<>());

        assertThat(governor.negotiate(r)).isEmpty();

        assertThat(r.getActiveExtensions()).isEmpty();
        assertThat(events(A2aExtensionGovernor.DENIED_EVENT)).singleElement()
                .satisfies(e -> assertThat(e.payload()).containsEntry("reason", "not_allowed"));
    }

    @Test
    void aWorkspaceWhoseSettingsCannotBeReadAllowsNothing() {
        when(workspaces.findById("ws-1")).thenThrow(new IllegalStateException("bundle not loaded"));
        A2aRequest r = hop(List.of(TS), new LinkedHashMap<>());

        governor.negotiate(r);

        assertThat(r.getActiveExtensions()).isEmpty();
    }

    @Test
    void aPeerThatRequiresAnExtensionTheWorkspaceDoesNotAllowIsUnreachable() {
        declared.add(new A2aExtensions.Declared("https://pay.example.org/a2a/payments/v1", true));
        A2aRequest r = hop(List.of(TS), new LinkedHashMap<>());

        Optional<A2aResponse> refused = governor.negotiate(r);

        assertThat(refused).isPresent();
        assertThat(refused.get().getHttpStatus()).isEqualTo(403);
        assertThat(refused.get().getErrorCode()).isEqualTo(A2aExtensionGovernor.NOT_ALLOWED_CODE);
        assertThat(refused.get().getErrorMessage()).contains("https://pay.example.org/a2a/payments/v1")
                .contains("does not allow").contains(A2aExtensionAllowList.KEY);
        assertThat(A2aRpcErrors.rpcCode(A2aExtensionGovernor.NOT_ALLOWED_CODE, "message/send"))
                .isEqualTo(A2aRpcErrors.GATEWAY_REFUSAL);
    }

    @Test
    void aPeerThatRequiresAnAllowedExtensionTheCallerDidNotAskForIsExtensionSupportRequired() {
        declared.set(1, new A2aExtensions.Declared(TRACE, true));
        A2aRequest r = hop(List.of(TS), new LinkedHashMap<>());

        Optional<A2aResponse> refused = governor.negotiate(r);

        assertThat(refused).isPresent();
        assertThat(refused.get().getHttpStatus()).isEqualTo(400);
        assertThat(refused.get().getErrorCode()).isEqualTo(A2aExtensionGovernor.SUPPORT_REQUIRED_CODE);
        assertThat(refused.get().getErrorMessage()).contains(TRACE).contains("A2A-Extensions");
        assertThat(A2aRpcErrors.rpcCode(A2aExtensionGovernor.SUPPORT_REQUIRED_CODE, "message/send"))
                .isEqualTo(A2aRpcErrors.EXTENSION_SUPPORT_REQUIRED);

        // Asked for, it is active and the hop goes on.
        A2aRequest asked = hop(List.of(TS, TRACE), new LinkedHashMap<>());
        assertThat(governor.negotiate(asked)).isEmpty();
        assertThat(asked.getActiveExtensions()).containsExactly(TS, TRACE);
    }

    @Test
    void extensionUrisThatAreNotActiveAreRemovedFromTheMessageSentAndRecorded() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("message", message(TS, SECRET));
        A2aRequest r = hop(List.of(TS), params);

        governor.negotiate(r);

        @SuppressWarnings("unchecked")
        Map<String, Object> sent = (Map<String, Object>) r.getParams().get("message");
        assertThat(sent.get("extensions")).isEqualTo(List.of(TS));
        assertThat(events(A2aExtensionGovernor.STRIPPED_EVENT)).singleElement().satisfies(e -> assertThat(e.payload())
                .containsEntry("extension_uri", SECRET).containsEntry("direction", "request")
                .containsEntry("reason", "not_active"));
    }

    @Test
    void extensionUrisThatAreNotActiveAreRemovedFromThePeersAnswer() {
        A2aRequest r = hop(List.of(TS), new LinkedHashMap<>());
        governor.negotiate(r);
        Map<String, Object> artifact = new LinkedHashMap<>(Map.of("artifactId", "a-1",
                "parts", List.of(Map.of("kind", "text", "text", "x"))));
        artifact.put("extensions", List.of(TRACE));
        Map<String, Object> status = new LinkedHashMap<>(Map.of("state", "completed"));
        status.put("message", message(SECRET, TS));
        Map<String, Object> task = new LinkedHashMap<>(Map.of("kind", "task", "id", "t-1"));
        task.put("status", status);
        task.put("artifacts", List.of(artifact));
        task.put("history", List.of(message(TRACE)));

        governor.stripAnswer(r, task);

        assertThat(artifact).doesNotContainKey("extensions");
        assertThat(status.get("message")).isInstanceOfSatisfying(Map.class,
                m -> assertThat(m.get("extensions")).isEqualTo(List.of(TS)));
        assertThat(((List<?>) task.get("history")).get(0)).isInstanceOfSatisfying(Map.class,
                m -> assertThat(m).doesNotContainKey("extensions"));
        // TRACE twice, SECRET once; TRACE is recorded once a day.
        assertThat(events(A2aExtensionGovernor.STRIPPED_EVENT)).extracting(e -> e.payload().get("extension_uri"))
.containsExactlyInAnyOrder(TRACE, SECRET);
    }

    @Test
    void streamEventsHaveTheirExtensionUrisRemoved() throws Exception {
        A2aRequest r = hop(List.of(TS), new LinkedHashMap<>());
        governor.negotiate(r);
        String event = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"kind\":\"artifact-update\",\"taskId\":\"t-1\","
                + "\"artifact\":{\"artifactId\":\"a-1\",\"parts\":[{\"kind\":\"text\",\"text\":\"x\"}],"
                + "\"extensions\":[\"" + TS + "\",\"" + SECRET + "\"]}}}";
        Iterator<A2aStreamEvent> guarded = governor.guard(r,
                List.of(A2aStreamEvent.of(event), A2aStreamEvent.end()).iterator());

        String out = guarded.next().data();
        assertThat(out).contains(TS).doesNotContain(SECRET);
        assertThat(JsonMapper.instance().readValue(out, Map.class)).isNotNull();
        assertThat(guarded.next().done()).isTrue();
    }

    @Test
    void anUnnegotiatedHopIsLeftAlone() {
        A2aRequest r = hop(null, new LinkedHashMap<>());   // the governor never ran: active is null
        Map<String, Object> body = new LinkedHashMap<>(Map.of("result", message(SECRET)));

        governor.stripAnswer(r, body);

        assertThat(events).isEmpty();
    }

    @Test
    void theServedCardListsOnlyTheExtensionsTheWorkspaceAllows() {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("name", "Travel");
        card.put("capabilities", Map.of("streaming", true, "extensions", List.of(
                Map.of("uri", TS, "required", false), Map.of("uri", SECRET, "required", true),
                Map.of("uri", TRACE))));

        Map<String, Object> served = governor.servedCard("ws-1", card);

        assertThat(served.get("capabilities")).isInstanceOfSatisfying(Map.class, caps -> {
            assertThat(caps.get("streaming")).isEqualTo(true);
            assertThat(((List<?>) caps.get("extensions")).stream().map(e -> ((Map<?, ?>) e).get("uri")).toList())
                    .isEqualTo(List.of(TS, TRACE));
        });
        assertThat((List<?>) ((Map<?, ?>) card.get("capabilities")).get("extensions")).hasSize(3);   // a copy

        allow(A2aExtensionAllowList.NONE_VALUE);
        assertThat(governor.servedCard("ws-1", card).get("capabilities"))
                .isInstanceOfSatisfying(Map.class, caps -> assertThat(caps).doesNotContainKey("extensions"));
    }
}
