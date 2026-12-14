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

import com.dvarahq.a2a.core.A2aCallerAuthenticator;
import com.dvarahq.a2a.core.chain.DefaultA2aFilterChain;
import com.dvarahq.a2a.core.filter.A2aAuditFilter;
import com.dvarahq.a2a.core.filter.A2aDelegationChainFilter;
import com.dvarahq.a2a.core.filter.A2aDelegationFilter;
import com.dvarahq.a2a.core.streaming.A2aStreamingConnector;
import com.dvarahq.a2a.core.streaming.A2aStreamingProperties;
import com.dvarahq.a2a.core.streaming.DefaultA2aStreamingService;
import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aApiKeyBinding;
import com.dvarahq.gateway.core.a2a.A2aApiKeyBindingRepository;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aDelegationChain;
import com.dvarahq.gateway.core.a2a.A2aDelegationCycleRule;
import com.dvarahq.gateway.core.a2a.A2aDelegationMode;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aHopRecord;
import com.dvarahq.gateway.core.a2a.A2aHopRepository;
import com.dvarahq.gateway.core.a2a.A2aLoopDetectionResult;
import com.dvarahq.gateway.core.a2a.A2aLoopDetector;
import com.dvarahq.gateway.core.a2a.A2aPolicyDecision;
import com.dvarahq.gateway.core.a2a.A2aPolicyEngine;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aSessionTracker;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The delegation guard on both doorways: each row of the issue's worked example (workspace acme-travel), the
 * parallel-branch case, observe mode, and a refused hop recorded but never reached.
 */
class A2aDelegationGuardTest {

    private static final String WS = "acme-travel";
    private static final String SESSION = "trip-42";

    private final A2aDelegationSigner signer = A2aDelegationSigner.fromSecrets("delegation-key-for-tests-0123456789abcdef", null);
    private A2aDelegationProperties properties;
    private A2aAuditWriter audit;
    private A2aHopRepository hops;
    private A2aDelegation delegation;
    private io.micrometer.core.instrument.simple.SimpleMeterRegistry meters;
    private final A2aApiKeyBindingRepository bindings = mock(A2aApiKeyBindingRepository.class);
    private final A2aAgentRepository agents = mock(A2aAgentRepository.class);

    @BeforeEach
    void setUp() {
        properties = new A2aDelegationProperties();
        audit = mock(A2aAuditWriter.class);
        hops = mock(A2aHopRepository.class);
        delegation = new A2aDelegation(signer, properties, audit);
        meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        delegation.setMeterRegistry(meters);
        delegation.setCallerAgents(new A2aCallerAgents(bindings, agents));
        when(bindings.findByApiKeyId(any())).thenReturn(Optional.empty());
        when(bindings.findByApiKeyId("k-budget")).thenReturn(Optional.of(new A2aApiKeyBinding("k-budget", WS, "budget")));
        for (String agent : List.of("planner", "budget", "weather", "fx", "tax")) {
            when(agents.findByAgentIdAndWorkspaceId(agent, WS)).thenReturn(Optional.of(A2aAgent.builder()
                    .agentId(agent).workspaceId(WS).endpointUrl("https://" + agent + ".example.com/a2a")
                    .authMode(A2aAuthMode.STORED).status(A2aAgentStatus.ACTIVE).build()));
        }
    }

    private void settings(A2aDelegationMode mode, A2aDelegationCycleRule rule, int maxDepth, boolean requireChain) {
        properties.setMode(mode);
        properties.setCycleRule(rule);
        properties.setMaxDepth(maxDepth);
        properties.setRequireChainForAgents(requireChain);
    }

    /** A chain as the gateway would have forwarded it, minted now. */
    private String chain(String... entries) {
        if (entries.length == 0) {
            return null;
        }
        long now = java.time.Instant.now().getEpochSecond();
        return signer.sign(new A2aDelegationChain(2, WS, SESSION, java.util.Arrays.stream(entries).map(A2aDelegationChain.Hop::fromV1).toList(), now, now + 900));
    }

    private static A2aRequest hop(String keyId, String target, String skill, String token, String operation) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("parts", new ArrayList<>(List.of(new LinkedHashMap<>(Map.of("kind", "text", "text", "work")))));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("message", message);
        return A2aRequest.builder().workspaceId(WS).apiKeyId(keyId).principal("raw-key").sessionId(SESSION)
                .traceId("tr").targetAgentId(target).skill(skill).operation(operation).params(params)
                .delegationToken(token).build();
    }

    // ---------------------------------------------------------------- message:send

    /** What reached the cap (550) and the connector (1000), if anything. */
    private final List<String> counted = new ArrayList<>();
    private final List<A2aRequest> forwarded = new ArrayList<>();

    private A2aFilter at(int order, java.util.function.Function<A2aRequest, A2aResponse> body) {
        return new A2aFilter() {
            @Override
            public A2aResponse filter(A2aRequest r, A2aFilterChain c) {
                A2aResponse answered = body.apply(r);
                return answered != null ? answered : c.doFilter(r);
            }

            @Override
            public int order() {
                return order;
            }
        };
    }

    private A2aResponse send(String keyId, String target, String skill, String token) {
        List<A2aFilter> filters = new ArrayList<>(List.of(
                new A2aAuditFilter(audit, hops),
                new A2aDelegationChainFilter(delegation),
                new A2aDelegationFilter(delegation),
                at(550, r -> {
                    counted.add(r.getTargetAgentId());
                    return null;
                }),
                at(1000, r -> {
                    forwarded.add(r);
                    return A2aResponse.builder().httpStatus(200).build();
                })));
        return new DefaultA2aFilterChain(filters).doFilter(hop(keyId, target, skill, token, "message/send"));
    }

    /** The code a message:send hop ended with, or null when it reached the peer. */
    private String sendCode(String keyId, String target, String skill, String token) {
        A2aResponse r = send(keyId, target, skill, token);
        return r.getHttpStatus() >= 400 ? r.getHttpStatus() + " " + r.getErrorCode() : null;
    }

    // ---------------------------------------------------------------- message:stream

    private DefaultA2aStreamingService streaming() {
        A2aCallerAuthenticator authenticator = mock(A2aCallerAuthenticator.class);
        when(authenticator.authenticate(anyString())).thenAnswer(inv -> ApiKey.builder().id(currentKey)
                .workspaceId(WS).name("key").build());
        A2aPolicyEngine policy = mock(A2aPolicyEngine.class);
        when(policy.evaluate(any())).thenReturn(A2aPolicyDecision.ALLOW);
        A2aLoopDetector loop = mock(A2aLoopDetector.class);
        when(loop.evaluate(any())).thenReturn(A2aLoopDetectionResult.NO_LOOP);
        A2aStreamingConnector connector = mock(A2aStreamingConnector.class);
        when(connector.openStream(any())).thenAnswer(inv -> {
            forwarded.add(inv.getArgument(0));
            return List.of(A2aStreamEvent.of("{\"result\":{}}")).iterator();
        });
        PiiEnforcer pii = PASS_THROUGH_PII;
        var service = new DefaultA2aStreamingService(authenticator, agents, mock(SecretProvider.class), policy, pii,
                loop, mock(A2aSessionTracker.class), audit, hops, connector, new A2aStreamingProperties());
        service.setDelegation(delegation);
        return service;
    }

    private String currentKey;

    private static final PiiEnforcer PASS_THROUGH_PII = new PiiEnforcer() {
        @Override public com.dvarahq.core.model.ChatRequest enforceRequest(com.dvarahq.core.model.ChatRequest r, String t) { return r; }
        @Override public com.dvarahq.core.model.ChatResponse enforceResponse(com.dvarahq.core.model.ChatResponse r, String t) { return r; }
        @Override public com.dvarahq.core.model.ChatRequest stripForCache(com.dvarahq.core.model.ChatRequest r, String t) { return r; }
        @Override public String enforceResponseBlob(String content, String workspaceId) { return content; }
        @Override public List<com.dvarahq.core.pii.PiiEdit> enforceResponseEdits(String content, String workspaceId) { return List.of(); }
        @Override public com.dvarahq.core.pii.PiiAction resolvedAction(String workspaceId) { return com.dvarahq.core.pii.PiiAction.REDACT; }
        @Override public String enforceBlob(String content, String workspaceId) { return content; }
    };

    /** The code a message:stream hop ended with, or null when it reached the peer. */
    private String streamCode(String keyId, String target, String skill, String token) {
        currentKey = keyId;
        try {
            Iterator<A2aStreamEvent> events = streaming().openStream(hop(keyId, target, skill, token, "message/stream"));
            while (events.hasNext()) {
                events.next();
            }
            return null;
        } catch (GatewayException e) {
            // The status the exception handler maps the thrown code to (A2aExceptionHandlerDelegationTest checks it).
            int status = e.getCode().endsWith("_CYCLE") || e.getCode().endsWith("_DEPTH_EXCEEDED") ? 409
                    : e.getCode().endsWith("_UNAVAILABLE") ? 503 : 403;
            return status + " " + e.getCode();
        }
    }

    /** Runs a hop on both doorways and asserts they agree; returns the outcome. */
    private String both(String keyId, String target, String skill, String... chain) {
        String token = chain(chain);
        String viaSend = sendCode(keyId, target, skill, token);
        String viaStream = streamCode(keyId, target, skill, token);
        assertThat(viaStream).as("message:stream agrees with message:send for %s -> %s", keyId, target)
                .isEqualTo(viaSend);
        return viaSend;
    }

    // ---------------------------------------------------------------- settings that cannot be read

    @Test
    void settingsThatCannotBeReadAndWereNeverReadRefuseTheHopOnBothDoorways() {
        delegation.setWorkspaceSettings(ws -> {
            throw new IllegalStateException("settings store down");
        });

        assertThat(both("k-user", "planner", "plan")).isEqualTo("503 A2A_DELEGATION_SETTINGS_UNAVAILABLE");
        assertThat(forwarded).isEmpty();
        assertThat(counted).isEmpty();
    }

    @Test
    void settingsThatCannotBeReadKeepTheWorkspacesLastKnownOnBothDoorways() {
        settings(A2aDelegationMode.OBSERVE, A2aDelegationCycleRule.AGENT_SKILL, 8, false);
        java.util.concurrent.atomic.AtomicBoolean down = new java.util.concurrent.atomic.AtomicBoolean();
        delegation.setWorkspaceSettings(ws -> {
            if (down.get()) {
                throw new IllegalStateException("settings store down");
            }
            return new com.dvarahq.gateway.core.a2a.A2aDelegationSettings(A2aDelegationMode.ENFORCE,
                    A2aDelegationCycleRule.AGENT, 8, false);
        });
        assertThat(both("k-user", "planner", "plan")).isNull();
        down.set(true);

        assertThat(both("k-shared", "planner", "itinerary", "planner::plan", "budget::price"))
                .as("the workspace's agent rule, not the fleet's observe + agent-skill")
                .isEqualTo("409 A2A_DELEGATION_CYCLE");
    }

    // ---------------------------------------------------------------- the worked example

    @Test
    void ruleAgent_refusesTheFirstBounce() {
        settings(A2aDelegationMode.ENFORCE, A2aDelegationCycleRule.AGENT, 8, false);

        assertThat(both("k-user", "planner", "plan")).isNull();
        assertThat(both("k-planner", "budget", "price", "planner::plan")).isNull();
        assertThat(both("k-shared", "planner", "itinerary", "planner::plan", "budget::price"))
                .isEqualTo("409 A2A_DELEGATION_CYCLE");
    }

    @Test
    void ruleAgentSkill_allowsTheFirstBounceAndRefusesTheRepeatedJob() {
        settings(A2aDelegationMode.ENFORCE, A2aDelegationCycleRule.AGENT_SKILL, 8, false);

        assertThat(both("k-user", "planner", "plan")).isNull();
        assertThat(both("k-planner", "budget", "price", "planner::plan")).isNull();
        assertThat(both("k-shared", "planner", "itinerary", "planner::plan", "budget::price")).isNull();
        assertThat(both("k-shared", "budget", "price", "planner::plan", "budget::price", "planner::itinerary"))
                .isEqualTo("409 A2A_DELEGATION_CYCLE");
    }

    /**
     * max-depth 3: the bounce at depth 3 is allowed and the 4th hop is refused. Distinct agents, so that the depth rule
     * and not the cycle rule decides (with the ping-pong the cycle rule, checked first, fires at the same hop).
     */
    @Test
    void maxDepth3_refusesTheFourthHop() {
        settings(A2aDelegationMode.ENFORCE, A2aDelegationCycleRule.AGENT_SKILL, 3, false);

        assertThat(both("k-user", "planner", "plan")).isNull();
        assertThat(both("k-shared", "planner", "itinerary", "planner::plan", "budget::price")).isNull();
        assertThat(both("k-shared", "tax", "file", "planner::plan", "budget::price", "fx::convert"))
                .isEqualTo("409 A2A_DELEGATION_DEPTH_EXCEEDED");
        assertThat(both("k-shared", "budget", "price", "planner::plan", "budget::price", "planner::itinerary"))
                .as("the ping-pong's 4th hop: the cycle rule is checked first").isEqualTo("409 A2A_DELEGATION_CYCLE");
    }

    /** budget -> fx after a new root from Budget's own key, with no chain, and require-chain-for-agents on. */
    @Test
    void requireChainForAgents_refusesAnAgentKeysHopWithNoChain() {
        for (A2aDelegationCycleRule rule : A2aDelegationCycleRule.values()) {
            settings(A2aDelegationMode.ENFORCE, rule, 8, true);
            assertThat(both("k-budget", "fx", "convert")).as(rule.value()).isEqualTo("403 A2A_DELEGATION_CHAIN_REQUIRED");
            assertThat(both("k-user", "fx", "convert")).as("a user's key needs no chain").isNull();
            assertThat(both("k-budget", "fx", "convert", "planner::plan", "budget::price"))
                    .as("the agent's key with its chain").isNull();
        }
        settings(A2aDelegationMode.ENFORCE, A2aDelegationCycleRule.AGENT_SKILL, 8, false);
        assertThat(both("k-budget", "fx", "convert")).as("not required: a new root").isNull();
    }

    /** Planner calls Budget and Weather at once: each branch carries [planner::plan], and neither is refused. */
    @Test
    void parallelBranchesAreNotRefused() {
        settings(A2aDelegationMode.ENFORCE, A2aDelegationCycleRule.AGENT, 2, false);

        assertThat(both("k-planner", "budget", "price", "planner::plan")).isNull();
        assertThat(both("k-planner", "weather", "forecast", "planner::plan")).isNull();
    }

    /** Observe mode lets every row through and writes the would-refuse event with observed: true. */
    @Test
    void observeModeLetsEveryRowThroughAndAuditsWhatItWouldRefuse() {
        settings(A2aDelegationMode.OBSERVE, A2aDelegationCycleRule.AGENT, 3, true);

        assertThat(both("k-shared", "planner", "itinerary", "planner::plan", "budget::price")).isNull();
        assertThat(both("k-shared", "tax", "file", "planner::plan", "budget::price", "fx::convert")).isNull();
        assertThat(both("k-budget", "fx", "convert")).isNull();

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(events.capture());
        List<AuditEvent> guard = events.getAllValues().stream()
                .filter(e -> e.eventType().startsWith("A2A_DELEGATION_")).toList();
        assertThat(guard).extracting(AuditEvent::eventType).containsExactly(
                "A2A_DELEGATION_CYCLE", "A2A_DELEGATION_CYCLE",
                "A2A_DELEGATION_DEPTH_EXCEEDED", "A2A_DELEGATION_DEPTH_EXCEEDED",
                "A2A_DELEGATION_CHAIN_REQUIRED", "A2A_DELEGATION_CHAIN_REQUIRED");
        assertThat(guard).allSatisfy(e -> assertThat(e.payload()).containsEntry("observed", true));
        assertThat(guard.get(0).payload()).containsEntry("chain", List.of("planner", "budget"))
                .containsEntry("depth", 3).containsEntry("rule", "agent").containsEntry("target_agent_id", "planner");
    }

    /**
     * In observe mode each hop enforce would refuse is recorded on its hop row with the reason, on both
     * doorways; a clean hop carries none.
     */
    @Test
    void observeModeRecordsTheWouldRefuseReasonOnTheHopRow() {
        settings(A2aDelegationMode.OBSERVE, A2aDelegationCycleRule.AGENT, 3, true);

        both("k-shared", "planner", "itinerary", "planner::plan", "budget::price");
        both("k-shared", "tax", "file", "planner::plan", "budget::price", "fx::convert");
        both("k-budget", "fx", "convert");
        both("k-shared", "budget", "price", "planner::plan");

        ArgumentCaptor<A2aHopRecord> rows = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops, atLeastOnce()).save(rows.capture());
        assertThat(rows.getAllValues()).extracting(A2aHopRecord::getDelegationWouldRefuse).containsExactly(
                "cycle", "cycle", "depth_exceeded", "depth_exceeded", "chain_required", "chain_required", null, null);
        assertThat(rows.getAllValues()).noneMatch(A2aHopRecord::isError);
    }

    /** A hop refused in enforce mode is unchanged: its error code says why, and it carries no would-refuse. */
    @Test
    void anEnforcedRefusalCarriesNoWouldRefuse() {
        settings(A2aDelegationMode.ENFORCE, A2aDelegationCycleRule.AGENT, 8, false);

        assertThat(both("k-shared", "planner", "itinerary", "planner::plan", "budget::price"))
                .isEqualTo("409 A2A_DELEGATION_CYCLE");

        ArgumentCaptor<A2aHopRecord> rows = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops, atLeastOnce()).save(rows.capture());
        assertThat(rows.getAllValues()).allSatisfy(r -> {
            assertThat(r.getDelegationWouldRefuse()).isNull();
            assertThat(r.getErrorCode()).isEqualTo("A2A_DELEGATION_CYCLE");
        });
    }

    /** A refused hop is recorded with its code and one audit event, and never reaches the cap or the peer. */
    @Test
    void aRefusedHopIsRecordedButNeverCountedOrReached() {
        settings(A2aDelegationMode.ENFORCE, A2aDelegationCycleRule.AGENT, 8, false);

        // Budget's own key: only a key bound to the chain's last agent is named as that agent.
        A2aResponse response = send("k-budget", "planner", "itinerary", chain("planner::plan", "budget::price"));

        assertThat(response.getHttpStatus()).isEqualTo(409);
        assertThat(response.getErrorMessage())
                .isEqualTo("Delegation cycle: agent planner is already in chain planner → budget.");
        assertThat(counted).as("the hop cap never saw it").isEmpty();
        assertThat(forwarded).as("the peer was never called").isEmpty();
        ArgumentCaptor<A2aHopRecord> row = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops).save(row.capture());
        assertThat(row.getValue().getErrorCode()).isEqualTo("A2A_DELEGATION_CYCLE");
        assertThat(row.getValue().isError()).isTrue();
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(events.capture());
        assertThat(events.getAllValues()).filteredOn(e -> e.eventType().equals("A2A_DELEGATION_CYCLE")).hasSize(1)
                .first().satisfies(e -> assertThat(e.payload()).containsEntry("observed", false)
                        .containsEntry("source_agent_id", "budget"));
    }

    @Test
    void anAllowedHopGoesOnToTheCapAndThePeerWithItsChainAppended() {
        settings(A2aDelegationMode.ENFORCE, A2aDelegationCycleRule.AGENT_SKILL, 8, false);

        send("k-shared", "planner", "itinerary", chain("planner::plan", "budget::price"));

        assertThat(counted).containsExactly("planner");
        assertThat(signer.verify(forwarded.get(0).getOutboundDelegation()).chain().labels())
                .containsExactly("planner::plan", "budget::price", "planner::itinerary");
    }

    @Test
    void modeOffChecksNothing() {
        settings(A2aDelegationMode.OFF, A2aDelegationCycleRule.AGENT, 1, true);

        assertThat(both("k-shared", "planner", "itinerary", "planner::plan", "budget::price")).isNull();
        assertThat(both("k-budget", "fx", "convert")).isNull();
    }

    // ---------------------------------------------------------------- visible refusals

    private double refused(String reason, String mode) {
        var c = meters.find("dvara_a2a_delegation_refused_total")
                .tags("workspace", WS, "reason", reason, "mode", mode).counter();
        return c == null ? 0 : c.count();
    }

    private long auditCount(String type) {
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, org.mockito.Mockito.atLeast(0)).write(events.capture());
        return events.getAllValues().stream().filter(e -> e.eventType().equals(type)).count();
    }

    /** Each refusal of the worked example writes exactly one audit event and counts once, on message:send. */
    @Test
    void eachRefusalIsAuditedOnceAndCountedOnce() {
        settings(A2aDelegationMode.ENFORCE, A2aDelegationCycleRule.AGENT, 3, true);

        sendCode("k-shared", "planner", "itinerary", chain("planner::plan", "budget::price"));
        sendCode("k-shared", "tax", "file", chain("planner::plan", "budget::price", "fx::convert"));
        sendCode("k-budget", "fx", "convert", null);
        sendCode("k-shared", "fx", "convert", "garbage");

        assertThat(auditCount("A2A_DELEGATION_CYCLE")).isEqualTo(1);
        assertThat(auditCount("A2A_DELEGATION_DEPTH_EXCEEDED")).isEqualTo(1);
        assertThat(auditCount("A2A_DELEGATION_CHAIN_REQUIRED")).isEqualTo(1);
        assertThat(auditCount("A2A_DELEGATION_CHAIN_INVALID")).isEqualTo(1);
        assertThat(refused("cycle", "enforce")).isEqualTo(1);
        assertThat(refused("depth_exceeded", "enforce")).isEqualTo(1);
        assertThat(refused("chain_required", "enforce")).isEqualTo(1);
        assertThat(refused("chain_invalid", "enforce")).isEqualTo(1);
    }

    @Test
    void observeModeCountsUnderItsOwnMode() {
        settings(A2aDelegationMode.OBSERVE, A2aDelegationCycleRule.AGENT, 8, false);

        sendCode("k-shared", "planner", "itinerary", chain("planner::plan", "budget::price"));

        assertThat(refused("cycle", "observe")).isEqualTo(1);
        assertThat(refused("cycle", "enforce")).isZero();
    }

    /** The depth of every checked hop is measured, so an admin can pick max-depth from real data. */
    @Test
    void theDepthOfEveryCheckedHopIsMeasured() {
        settings(A2aDelegationMode.ENFORCE, A2aDelegationCycleRule.AGENT_SKILL, 8, false);

        sendCode("k-user", "planner", "plan", null);
        sendCode("k-planner", "budget", "price", chain("planner::plan"));
        sendCode("k-shared", "planner", "itinerary", chain("planner::plan", "budget::price"));

        var depth = meters.find("dvara_a2a_delegation_depth").tags("workspace", WS).summary();
        assertThat(depth.count()).isEqualTo(3);
        assertThat(depth.totalAmount()).isEqualTo(1 + 2 + 3);
        assertThat(depth.max()).isEqualTo(3);
    }

    /** Allowed and refused hops are recorded with their chain (agent ids) and depth. */
    @Test
    void theHopRowCarriesTheChainAndTheDepth() {
        settings(A2aDelegationMode.ENFORCE, A2aDelegationCycleRule.AGENT, 8, false);

        sendCode("k-planner", "budget", "price", chain("planner::plan"));
        sendCode("k-shared", "planner", "itinerary", chain("planner::plan", "budget::price"));
        sendCode("k-user", "planner", "plan", null);

        ArgumentCaptor<A2aHopRecord> rows = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops, org.mockito.Mockito.times(3)).save(rows.capture());
        A2aHopRecord allowed = rows.getAllValues().get(0);
        assertThat(allowed.getDelegationChain()).containsExactly("planner");
        assertThat(allowed.getDelegationDepth()).isEqualTo(2);
        assertThat(allowed.isError()).isFalse();
        A2aHopRecord refusedRow = rows.getAllValues().get(1);
        assertThat(refusedRow.getDelegationChain()).containsExactly("planner", "budget");
        assertThat(refusedRow.getDelegationDepth()).isEqualTo(3);
        assertThat(refusedRow.getErrorCode()).isEqualTo("A2A_DELEGATION_CYCLE");
        A2aHopRecord root = rows.getAllValues().get(2);
        assertThat(root.getDelegationChain()).isEmpty();
        assertThat(root.getDelegationDepth()).isEqualTo(1);
    }

    @Test
    void withTheGuardOffTheHopRowHasNoChain() {
        settings(A2aDelegationMode.OFF, A2aDelegationCycleRule.AGENT, 8, false);

        sendCode("k-planner", "budget", "price", chain("planner::plan"));

        ArgumentCaptor<A2aHopRecord> row = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops).save(row.capture());
        assertThat(row.getValue().getDelegationDepth()).isNull();
        assertThat(row.getValue().getDelegationChain()).isNull();
    }

    /** The streaming doorway records the same chain and depth on its hop row. */
    @Test
    void aStreamedHopRowCarriesTheChainAndTheDepthToo() {
        settings(A2aDelegationMode.ENFORCE, A2aDelegationCycleRule.AGENT, 8, false);

        assertThat(streamCode("k-shared", "planner", "itinerary", chain("planner::plan", "budget::price")))
                .isEqualTo("409 A2A_DELEGATION_CYCLE");

        ArgumentCaptor<A2aHopRecord> row = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops).save(row.capture());
        assertThat(row.getValue().getDelegationChain()).containsExactly("planner", "budget");
        assertThat(row.getValue().getDelegationDepth()).isEqualTo(3);
    }
}
