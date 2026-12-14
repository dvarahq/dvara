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
import com.dvarahq.a2a.core.upstream.A2aUpstreamConnector;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aDelegationChain;
import com.dvarahq.gateway.core.a2a.A2aDelegationMode;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Mint, forward, return and verify the delegation chain on the message:send doorway. */
@ExtendWith(OutputCaptureExtension.class)
class A2aDelegationTest {

    private static final long NOW = 1_790_000_000L;

    private final AtomicLong now = new AtomicLong(NOW);
    private final A2aDelegationSigner signer = A2aDelegationSigner.fromSecrets(null, "audit-secret-for-tests-0123456789");
    private A2aDelegationProperties properties;
    private A2aAuditWriter audit;
    private A2aDelegation delegation;

    @BeforeEach
    void setUp() {
        properties = new A2aDelegationProperties();
        audit = mock(A2aAuditWriter.class);
        delegation = new A2aDelegation(signer, properties, audit, now::get);
    }

    /** A hop as it leaves the controller: authenticated, with a message, and the chain the caller returned. */
    private static A2aRequest hop(String workspace, String session, String target, String skill, String token) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("parts", List.of(Map.of("kind", "text", "text", "work")));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("message", message);
        return A2aRequest.builder().workspaceId(workspace).sessionId(session).targetAgentId(target).skill(skill)
                .operation("message/send").params(params).traceId("tr").delegationToken(token).build();
    }

    /** Runs the two delegation filters with a terminal that records what would be forwarded. */
    private A2aResponse send(A2aRequest request, List<A2aRequest> forwarded) {
        A2aFilter terminal = new A2aFilter() {
            @Override
            public A2aResponse filter(A2aRequest r, com.dvarahq.gateway.core.a2a.A2aFilterChain c) {
                forwarded.add(r);
                return A2aResponse.builder().httpStatus(200).build();
            }

            @Override
            public int order() {
                return 1000;
            }
        };
        return new DefaultA2aFilterChain(List.of(new A2aDelegationChainFilter(delegation),
                new A2aDelegationFilter(delegation), terminal)).doFilter(request);
    }

    private A2aDelegationChain read(String token) {
        return signer.verify(token).chain();
    }

    @SuppressWarnings("unchecked")
    private static Object metadataToken(A2aRequest r) {
        Map<String, Object> message = (Map<String, Object>) r.getParams().get("message");
        return message.get("metadata") instanceof Map<?, ?> m ? m.get(A2aDelegation.METADATA_KEY) : null;
    }

    @Test
    void aRoundTripMintsForwardsReturnsAndVerifies() {
        List<A2aRequest> forwarded = new ArrayList<>();

        // user -> planner: a new root.
        assertThat(send(hop("acme-travel", "trip-42", "planner", "plan", null), forwarded).getHttpStatus()).isEqualTo(200);
        String toPlanner = forwarded.get(0).getOutboundDelegation();
        assertThat(read(toPlanner).labels()).containsExactly("planner::plan");
        assertThat(read(toPlanner).expiresAt()).isEqualTo(NOW + 900);
        assertThat(metadataToken(forwarded.get(0))).isEqualTo(toPlanner);

        // planner -> budget, returning the chain it was given.
        now.addAndGet(30);
        assertThat(send(hop("acme-travel", "trip-42", "budget", "price", toPlanner), forwarded).getHttpStatus()).isEqualTo(200);
        A2aRequest second = forwarded.get(1);
        assertThat(second.getDelegation().labels()).containsExactly("planner::plan");
        A2aDelegationChain toBudget = read(second.getOutboundDelegation());
        assertThat(toBudget.labels()).containsExactly("planner::plan", "budget::price");
        assertThat(toBudget.expiresAt()).as("the root's expiry, never extended").isEqualTo(NOW + 900);
        verify(audit, never()).write(org.mockito.ArgumentMatchers.any());
    }

    /** Planner calls Budget and Weather at once: each branch carries its own chain. */
    @Test
    void parallelBranchesCarryTheirOwnChains() {
        List<A2aRequest> forwarded = new ArrayList<>();
        send(hop("acme-travel", "trip-42", "planner", "plan", null), forwarded);
        String toPlanner = forwarded.get(0).getOutboundDelegation();

        send(hop("acme-travel", "trip-42", "budget", "price", toPlanner), forwarded);
        send(hop("acme-travel", "trip-42", "weather", "forecast", toPlanner), forwarded);

        assertThat(read(forwarded.get(1).getOutboundDelegation()).labels()).containsExactly("planner::plan", "budget::price");
        assertThat(read(forwarded.get(2).getOutboundDelegation()).labels()).containsExactly("planner::plan", "weather::forecast");
    }

    @Test
    void aChainInTheMessageMetadataIsReadWhenTheHeaderIsMissing() {
        List<A2aRequest> forwarded = new ArrayList<>();
        send(hop("acme-travel", "trip-42", "planner", "plan", null), forwarded);
        String toPlanner = forwarded.get(0).getOutboundDelegation();

        A2aRequest back = hop("acme-travel", "trip-42", "budget", "price", null);
        back.setDelegationToken(A2aDelegation.inboundToken(null, forwarded.get(0).getParams()));
        send(back, forwarded);

        assertThat(read(forwarded.get(1).getOutboundDelegation()).depth()).isEqualTo(2);
        assertThat(A2aDelegation.inboundToken(" hdr ", forwarded.get(0).getParams())).as("the header wins").isEqualTo("hdr");
        assertThat(toPlanner).isNotNull();
    }

    private void assertRefused(A2aRequest request, String reason, CapturedOutput output) {
        String token = request.getDelegationToken();
        List<A2aRequest> forwarded = new ArrayList<>();
        A2aResponse response = send(request, forwarded);

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("A2A_DELEGATION_CHAIN_INVALID");
        assertThat(forwarded).as("a refused hop never reaches its peer").isEmpty();
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(event.capture());
        AuditEvent last = event.getValue();
        assertThat(last.eventType()).isEqualTo("A2A_DELEGATION_CHAIN_INVALID");
        assertThat(last.payload()).containsEntry("reason", reason).containsEntry("observed", false);
        assertThat(last.payload().values()).doesNotContain(token);
        assertThat(output.getAll()).as("the token is never logged").doesNotContain(token);
    }

    private String rootToken(String workspace, String session) {
        List<A2aRequest> forwarded = new ArrayList<>();
        send(hop(workspace, session, "planner", "plan", null), forwarded);
        return forwarded.get(0).getOutboundDelegation();
    }

    @Test
    void aChangedChainIsRefusedAndAudited(CapturedOutput output) {
        String token = rootToken("acme-travel", "trip-42");
        String payload = new String(java.util.Base64.getUrlDecoder().decode(token.substring(0, token.indexOf('.'))),
                java.nio.charset.StandardCharsets.UTF_8);
        String edited = payload.replace("[{\"a\":\"planner\",\"s\":\"plan\"}]", "[]");
        assertThat(edited).isNotEqualTo(payload);
        String forged = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                edited.getBytes(java.nio.charset.StandardCharsets.UTF_8)) + token.substring(token.indexOf('.'));
        assertRefused(hop("acme-travel", "trip-42", "budget", "price", forged), "signature", output);
    }

    @Test
    void aChainSignedWithAnotherKeyIsRefused(CapturedOutput output) {
        String foreign = A2aDelegationSigner.fromSecrets("another-install-0123456789abcdef-0123", null).sign(
                A2aDelegationChain.root("acme-travel", "trip-42", A2aDelegationChain.Hop.of("planner", "plan"), NOW, 900));
        assertRefused(hop("acme-travel", "trip-42", "budget", "price", foreign), "signature", output);
    }

    /** globex replays acme's chain. */
    @Test
    void aChainFromAnotherWorkspaceIsRefused(CapturedOutput output) {
        String acme = rootToken("acme-travel", "trip-42");
        assertRefused(hop("globex", "trip-42", "budget", "price", acme), "workspace", output);
    }

    @Test
    void anExpiredChainIsRefused(CapturedOutput output) {
        String token = rootToken("acme-travel", "trip-42");
        now.addAndGet(900);
        assertRefused(hop("acme-travel", "trip-42", "budget", "price", token), "expired", output);
    }

    @Test
    void aChainFromAnotherSessionIsRefused(CapturedOutput output) {
        String token = rootToken("acme-travel", "trip-42");
        assertRefused(hop("acme-travel", "trip-99", "budget", "price", token), "session", output);
    }

    @Test
    void garbageIsRefusedAsUnreadable(CapturedOutput output) {
        assertRefused(hop("acme-travel", "trip-42", "budget", "price", "not-a-chain"), "malformed", output);
    }

    /** Mode off: no chain is read or forwarded, and one the caller put in the metadata is taken out. */
    @Test
    void withModeOffNothingIsCheckedOrForwarded() {
        String token = rootToken("acme-travel", "trip-42");
        properties.setMode(A2aDelegationMode.OFF);
        A2aRequest back = hop("acme-travel", "trip-99", "budget", "price", "not-a-chain");
        A2aDelegation.writeMetadata(back, token);
        List<A2aRequest> forwarded = new ArrayList<>();

        assertThat(send(back, forwarded).getHttpStatus()).isEqualTo(200);
        assertThat(forwarded.get(0).getOutboundDelegation()).isNull();
        assertThat(metadataToken(forwarded.get(0))).isNull();
    }

    /** With no key the gateway cannot sign, so it runs as off and never forwards an unsigned chain. */
    @Test
    void withNoSigningKeyTheGuardRunsAsOff() {
        A2aDelegation keyless = new A2aDelegation(A2aDelegationSigner.fromSecrets(null, null), properties, audit, now::get);
        A2aRequest request = hop("acme-travel", "trip-42", "planner", "plan", "anything");

        assertThat(keyless.mode("acme-travel")).isEqualTo(A2aDelegationMode.OFF);
        assertThat(keyless.admit(request)).isEmpty();
        keyless.forward(request);
        assertThat(request.getOutboundDelegation()).isNull();
    }

    @Test
    void theUnverifiedSessionHintIsReadOnlyWhenSafe() {
        String token = rootToken("acme-travel", "trip-42");
        assertThat(A2aDelegation.unverifiedSessionId(token)).isEqualTo("trip-42");
        assertThat(A2aDelegation.unverifiedSessionId("garbage")).isNull();
        assertThat(A2aDelegation.unverifiedSessionId(null)).isNull();
    }

    /** The real connector sends the chain to the peer as X-Dvara-Delegation and in the message metadata. */
    @Test
    void theConnectorForwardsTheChainToThePeer() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        A2aRequest request = hop("acme-travel", "trip-42", "planner", "plan", null);
        request.setResolvedAgent(A2aAgent.builder().agentId("planner").endpointUrl("https://planner.example.com/a2a").build());
        delegation.admit(request);
        delegation.forward(request);
        String token = request.getOutboundDelegation();

        server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo("https://planner.example.com/a2a"))
                .andExpect(method(POST))
                .andExpect(header(A2aDelegation.HEADER, token))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers
                        .jsonPath("$.params.message.metadata['dvara.delegation']").value(token))
                .andRespond(withSuccess("{\"jsonrpc\":\"2.0\",\"id\":\"tr\",\"result\":{}}", APPLICATION_JSON));

        assertThat(new A2aUpstreamConnector(builder.build()).filter(request, null).getHttpStatus()).isEqualTo(200);
        server.verify();
    }
    /**
     * A peer's reply that echoes the forwarded message (a task's history, a status message, a nested artifact)
     * comes back without the token at any depth; everything else is kept, and the input is not changed.
     */
    @Test
    void aReplyLosesEveryTokenTheGatewayPutInAndKeepsTheRest() {
        String token = rootToken("acme-travel", "trip-42");
        Map<String, Object> echoed = new LinkedHashMap<>(Map.of("role", "user", "parts",
                List.of(Map.of("kind", "text", "text", "price it")),
                "metadata", new LinkedHashMap<>(Map.of("dvara.delegation", token, "skill", "price"))));
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("kind", "task");
        task.put("id", "t-1");
        task.put("history", List.of(echoed));
        task.put("status", Map.of("state", "completed", "message", echoed));

        Map<String, Object> clean = A2aDelegation.withoutToken(task);

        assertThat(clean.toString()).doesNotContain(token).doesNotContain("dvara.delegation");
        assertThat(clean).containsEntry("id", "t-1");
        assertThat(((List<?>) clean.get("history")).get(0)).isEqualTo(Map.of("role", "user",
                "parts", List.of(Map.of("kind", "text", "text", "price it")), "metadata", Map.of("skill", "price")));
        assertThat(task.toString()).as("the input is not changed").contains(token);
        Map<String, Object> plain = Map.of("kind", "message");
        assertThat(A2aDelegation.withoutToken(plain)).as("nothing to take out: the same object").isSameAs(plain);
    }

    /** An SSE event's data: parsed and cleaned when it names the key, left alone when it does not. */
    @Test
    void aStreamEventLosesItsToken() {
        String token = rootToken("acme-travel", "trip-42");
        String event = "{\"result\":{\"kind\":\"status-update\",\"status\":{\"message\":{\"metadata\":"
                + "{\"dvara.delegation\":\"" + token + "\",\"skill\":\"price\"}}}}}";

        assertThat(A2aDelegation.eventWithoutToken(event)).doesNotContain(token).contains("\"skill\":\"price\"");
        String plain = "{\"result\":{\"kind\":\"status-update\"}}";
        assertThat(A2aDelegation.eventWithoutToken(plain)).isSameAs(plain);
        assertThat(A2aDelegation.eventWithoutToken("not json \"dvara.delegation\": \"" + token + "\""))
                .as("unreadable data still loses the token").doesNotContain(token);
    }

    /** BR-002 — a root chain that records its caller lives for caller-chain-ttl; one with no caller keeps chain-ttl. */
    @Test
    void aChainThatRecordsItsCallerLivesAsLongAsARun() {
        A2aRequest person = hop("acme-travel", "trip-42", "planner", "plan", null);
        person.setAuthSubject("u-42");
        person.setAuthIssuer("https://idp.example");
        assertThat(delegation.next(person).expiresAt()).isEqualTo(NOW + 3600);

        assertThat(delegation.next(hop("acme-travel", "trip-42", "planner", "plan", null)).expiresAt())
                .isEqualTo(NOW + 900);

        properties.setCallerChainTtl(java.time.Duration.ofMinutes(5));
        assertThat(delegation.next(person).expiresAt()).as("never shorter than chain-ttl").isEqualTo(NOW + 900);
    }

    /** Another plane reads the chain a run's runtime passes on: signature, workspace, expiry and agent. */
    @Test
    void anotherPlaneReadsTheChainTheGatewaySigned() {
        A2aRequest person = hop("acme-travel", "trip-42", "planner", "plan", null);
        person.setAuthSubject("u-42");
        person.setAuthIssuer("https://idp.example");
        String token = signer.sign(delegation.next(person));

        var read = delegation.read(token, "acme-travel", "planner");
        assertThat(read).isInstanceOf(com.dvarahq.gateway.core.a2a.DelegationChainReader.Valid.class);
        assertThat(((com.dvarahq.gateway.core.a2a.DelegationChainReader.Valid) read).chain().caller().subject())
                .isEqualTo("u-42");
        assertThat(delegation.read(token, "acme-travel", null))
                .isInstanceOf(com.dvarahq.gateway.core.a2a.DelegationChainReader.Valid.class);
        assertThat(delegation.read(token, "other-ws", "planner"))
                .isEqualTo(new com.dvarahq.gateway.core.a2a.DelegationChainReader.Invalid("workspace"));
        assertThat(delegation.read(token, "acme-travel", "booker"))
                .isEqualTo(new com.dvarahq.gateway.core.a2a.DelegationChainReader.Invalid("agent_binding"));
        assertThat(delegation.read("not-a-chain", "acme-travel", "planner"))
                .isInstanceOf(com.dvarahq.gateway.core.a2a.DelegationChainReader.Invalid.class);
        assertThat(delegation.read(null, "acme-travel", "planner"))
                .isInstanceOf(com.dvarahq.gateway.core.a2a.DelegationChainReader.Ignored.class);

        now.set(NOW + 3600);
        assertThat(delegation.read(token, "acme-travel", "planner"))
                .isEqualTo(new com.dvarahq.gateway.core.a2a.DelegationChainReader.Invalid("expired"));

        properties.setMode(A2aDelegationMode.OFF);
        assertThat(delegation.read("not-a-chain", "acme-travel", "planner"))
                .as("mode off: the chain is ignored")
                .isInstanceOf(com.dvarahq.gateway.core.a2a.DelegationChainReader.Ignored.class);
    }
}
