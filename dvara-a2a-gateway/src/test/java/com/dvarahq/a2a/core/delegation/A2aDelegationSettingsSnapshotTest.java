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
package com.dvarahq.a2a.core.delegation;

import com.dvarahq.a2a.core.chain.DefaultA2aFilterChain;
import com.dvarahq.a2a.core.filter.A2aDelegationChainFilter;
import com.dvarahq.a2a.core.filter.A2aDelegationFilter;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aDelegationChain;
import com.dvarahq.gateway.core.a2a.A2aDelegationCycleRule;
import com.dvarahq.gateway.core.a2a.A2aDelegationMode;
import com.dvarahq.gateway.core.a2a.A2aDelegationSettings;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * A workspace's delegation settings hold for the whole hop: a failed read never falls back to weaker fleet
 * defaults, and a settings change while a hop is in flight cannot make its checks disagree.
 */
class A2aDelegationSettingsSnapshotTest {

    private static final String WS = "acme-travel";
    private static final String SESSION = "trip-42";

    private static final A2aDelegationSettings STRICT =
            new A2aDelegationSettings(A2aDelegationMode.ENFORCE, A2aDelegationCycleRule.AGENT, 3, true);
    private static final A2aDelegationSettings OFF =
            new A2aDelegationSettings(A2aDelegationMode.OFF, A2aDelegationCycleRule.AGENT_SKILL, 8, false);

    private final A2aDelegationSigner signer =
            A2aDelegationSigner.fromSecrets("delegation-key-for-tests-0123456789abcdef", null);
    private A2aDelegationProperties properties;
    private A2aAuditWriter audit;
    private A2aDelegation delegation;
    private final List<String> counted = new ArrayList<>();
    private final List<A2aRequest> forwarded = new ArrayList<>();

    @BeforeEach
    void setUp() {
        properties = new A2aDelegationProperties();
        audit = mock(A2aAuditWriter.class);
        delegation = new A2aDelegation(signer, properties, audit);
    }

    /** Each read takes the next answer; the last one repeats. An exception is thrown, as a failed read. */
    private void answers(Object... answers) {
        Deque<Object> queue = new ArrayDeque<>(List.of(answers));
        delegation.setWorkspaceSettings(ws -> {
            Object next = queue.size() > 1 ? queue.pop() : queue.peek();
            if (next instanceof RuntimeException e) {
                throw e;
            }
            return (A2aDelegationSettings) next;
        });
    }

    private static final RuntimeException DOWN = new IllegalStateException("settings store down");

    private String chain(String... entries) {
        long now = java.time.Instant.now().getEpochSecond();
        return signer.sign(new A2aDelegationChain(2, WS, SESSION,
                java.util.Arrays.stream(entries).map(A2aDelegationChain.Hop::fromV1).toList(), now, now + 900));
    }

    private A2aResponse send(String target, String skill, String token) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("parts", List.of(Map.of("kind", "text", "text", "work")));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("message", message);
        A2aRequest request = A2aRequest.builder().workspaceId(WS).apiKeyId("k-app").sessionId(SESSION).traceId("tr")
                .targetAgentId(target).skill(skill).operation("message/send").params(params).delegationToken(token)
                .build();
        return new DefaultA2aFilterChain(List.of(new A2aDelegationChainFilter(delegation),
                new A2aDelegationFilter(delegation), at(550, r -> counted.add(r.getTargetAgentId())),
                at(1000, forwarded::add))).doFilter(request);
    }

    private static A2aFilter at(int order, java.util.function.Consumer<A2aRequest> body) {
        return new A2aFilter() {
            @Override
            public A2aResponse filter(A2aRequest r, A2aFilterChain c) {
                body.accept(r);
                return order == 1000 ? A2aResponse.builder().httpStatus(200).build() : c.doFilter(r);
            }

            @Override
            public int order() {
                return order;
            }
        };
    }

    @Test
    void aFailedReadKeepsTheWorkspacesLastKnownSettings() {
        answers(STRICT, DOWN);

        assertThat(delegation.settings(WS)).isEqualTo(STRICT);
        assertThat(delegation.settings(WS)).as("after a failed read, not the fleet defaults").isEqualTo(STRICT);
    }

    @Test
    void aWorkspaceWithNoOverrideReadsAsTheFleetDefaults() {
        delegation.setWorkspaceSettings(ws -> null);

        assertThat(send("planner", "plan", null).getHttpStatus()).isEqualTo(200);
        assertThat(delegation.settings(WS)).isEqualTo(properties.defaults());
    }

    /** Mode off -> enforce mid-hop: the chain was skipped on arrival and a new root forwarded, so it was reset. */
    @Test
    void aModeChangeAfterAdmissionDoesNotResetTheChain() {
        answers(OFF, A2aDelegationSettings.DEFAULTS);

        send("fx", "convert", chain("planner::plan", "budget::price"));

        assertThat(forwarded.getFirst().getOutboundDelegation())
                .as("the whole hop runs as it was admitted: off, so no chain is minted").isNull();
    }

    /** Mode enforce -> off mid-hop: the chain was verified on arrival and then dropped instead of forwarded. */
    @Test
    void aModeChangeAfterAdmissionDoesNotDropTheChain() {
        answers(A2aDelegationSettings.DEFAULTS, OFF);

        send("fx", "convert", chain("planner::plan", "budget::price"));

        String out = forwarded.getFirst().getOutboundDelegation();
        assertThat(out).isNotNull();
        assertThat(signer.verify(out).chain().depth()).isEqualTo(3);
    }

    /**
     * Fault injection: a workspace stricter than weak fleet defaults, and a read that fails between two hops. The
     * second hop is a first bounce, a cycle under the workspace's agent rule and not under the defaults' agent-skill.
     */
    @Test
    void aFailedReadStillRefusesWhatTheWorkspacesOwnSettingsRefuse() {
        properties.setMode(A2aDelegationMode.OBSERVE);
        answers(STRICT, DOWN);
        assertThat(send("planner", "plan", null).getHttpStatus()).isEqualTo(200);

        A2aResponse bounce = send("planner", "itinerary", chain("planner::plan", "budget::price"));

        assertThat(bounce.getHttpStatus()).isEqualTo(409);
        assertThat(bounce.getErrorCode()).isEqualTo("A2A_DELEGATION_CYCLE");
        assertThat(forwarded).hasSize(1);
        assertThat(counted).hasSize(1);
    }

    @Test
    void aFailedReadWithNoLastKnownSettingsIsRefusedAs503BeforeForwardingOrCounting() {
        answers(DOWN);

        A2aResponse refused = send("planner", "plan", null);

        assertThat(refused.getHttpStatus()).isEqualTo(503);
        assertThat(refused.getErrorCode()).isEqualTo(A2aDelegation.SETTINGS_UNAVAILABLE);
        assertThat(forwarded).isEmpty();
        assertThat(counted).isEmpty();
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(events.capture());
        assertThat(events.getAllValues()).extracting(AuditEvent::eventType)
                .contains("A2A_DELEGATION_SETTINGS_UNAVAILABLE");
    }

    @Test
    void aReadThatWorksAgainIsUsedAgain() {
        answers(DOWN, OFF);

        assertThat(send("planner", "plan", null).getHttpStatus()).isEqualTo(503);
        assertThat(send("planner", "plan", null).getHttpStatus()).isEqualTo(200);
    }
}
