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

import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aDelegationCycleRule;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * An agent id or a skill containing {@code ::} no longer breaks the cycle rules. Format 1 of the token joined
 * each hop into one string, {@code agentId::skill}, and split it at the first {@code ::}. Format 2 keeps the two apart;
 * format 1 still verifies until it expires.
 */
class A2aDelegationAgentIdSeparatorTest {

    private static final String WS = "acme-travel";
    private static final String SESSION = "trip-42";
    private static final String SECRET = "delegation-key-for-separator-tests";

    private final A2aDelegationSigner signer = A2aDelegationSigner.fromSecrets(SECRET, null);
    private final A2aDelegationProperties properties = new A2aDelegationProperties();
    private A2aDelegation delegation;

    @BeforeEach
    void setUp() {
        delegation = new A2aDelegation(signer, properties, mock(A2aAuditWriter.class));
    }

    private static A2aRequest hop(String target, String skill, String token) {
        return A2aRequest.builder().workspaceId(WS).apiKeyId("k-app").principal("acme-app").sessionId(SESSION)
                .traceId("tr").targetAgentId(target).skill(skill).operation("message/send")
                .params(new LinkedHashMap<>()).delegationToken(token).build();
    }

    /** Admits and guards one hop, and forwards it when allowed. @return the refusal, or empty with the token forwarded */
    private Optional<A2aResponse> send(A2aRequest request) {
        Optional<A2aResponse> refused = delegation.admit(request);
        if (refused.isEmpty()) {
            refused = delegation.guard(request);
        }
        if (refused.isEmpty()) {
            delegation.forward(request);
        }
        return refused;
    }

    /** The missed cycle: fx::v2 → budget → fx::v2 is a repeat of agent fx::v2, and the message names it whole. */
    @Test
    void underTheAgentRuleARepeatOfAnAgentWhoseIdHoldsTheSeparatorIsRefused() {
        properties.setCycleRule(A2aDelegationCycleRule.AGENT);
        A2aRequest toFx = hop("fx::v2", "convert", null);
        assertThat(send(toFx)).isEmpty();
        A2aRequest toBudget = hop("budget", "price", toFx.getOutboundDelegation());
        assertThat(send(toBudget)).isEmpty();

        Optional<A2aResponse> back = send(hop("fx::v2", "convert", toBudget.getOutboundDelegation()));

        assertThat(back).as("fx::v2 is already in the chain").isPresent();
        assertThat(back.get().getErrorCode()).isEqualTo("A2A_DELEGATION_CYCLE");
        assertThat(back.get().getErrorMessage())
                .isEqualTo("Delegation cycle: agent fx::v2 is already in chain fx::v2 → budget.");
    }

    /** planner → fx::v2 → planner: refused, and the chain in the message names fx::v2, not fx. */
    @Test
    void theRefusalNamesTheAgentWhole() {
        properties.setCycleRule(A2aDelegationCycleRule.AGENT);
        A2aRequest toPlanner = hop("planner", "plan", null);
        send(toPlanner);
        A2aRequest toFx = hop("fx::v2", "convert", toPlanner.getOutboundDelegation());
        assertThat(send(toFx)).isEmpty();

        Optional<A2aResponse> back = send(hop("planner", "itinerary", toFx.getOutboundDelegation()));

        assertThat(back).get().extracting(A2aResponse::getErrorMessage)
                .isEqualTo("Delegation cycle: agent planner is already in chain planner → fx::v2.");
    }

    /** The false cycle: agent a::b with skill c, then agent a with skill b::c, are two different hops. */
    @Test
    void underTheAgentSkillRuleTwoHopsThatJoinToTheSameStringAreNotARepeat() {
        properties.setCycleRule(A2aDelegationCycleRule.AGENT_SKILL);
        A2aRequest first = hop("a::b", "c", null);
        assertThat(send(first)).isEmpty();

        A2aRequest second = hop("a", "b::c", first.getOutboundDelegation());
        assertThat(send(second)).as("a legal hop").isEmpty();

        // The same agent and skill again is still a repeat.
        assertThat(send(hop("a::b", "c", second.getOutboundDelegation()))).get()
                .extracting(A2aResponse::getErrorCode).isEqualTo("A2A_DELEGATION_CYCLE");
    }

    /** The gateway signs format 2 only: structured entries. */
    @Test
    void aForwardedChainIsSignedInFormat2WithStructuredEntries() throws Exception {
        A2aRequest request = hop("fx::v2", "convert", null);
        send(request);

        Map<?, ?> body = payload(request.getOutboundDelegation());
        assertThat(body.get("v")).isEqualTo(2);
        assertThat(body.get("chain")).isEqualTo(List.of(Map.of("a", "fx::v2", "s", "convert")));
    }

    /** A format-1 chain signed before the upgrade still verifies, and a hop is appended to it in format 2. */
    @Test
    void aFormat1ChainMintedBeforeTheUpgradeIsStillAccepted() throws Exception {
        long now = java.time.Instant.now().getEpochSecond();
        String v1 = v1Token(List.of("planner::plan", "budget::price"), now - 60, now + 840);

        A2aRequest request = hop("weather", "forecast", v1);
        assertThat(send(request)).isEmpty();

        assertThat(request.getDelegation().agents()).containsExactly("planner", "budget");
        Map<?, ?> next = payload(request.getOutboundDelegation());
        assertThat(next.get("v")).isEqualTo(2);
        assertThat(next.get("exp")).as("the root's expiry is kept").isEqualTo((int) (now + 840));
        assertThat(next.get("chain")).isEqualTo(List.of(Map.of("a", "planner", "s", "plan"),
                Map.of("a", "budget", "s", "price"), Map.of("a", "weather", "s", "forecast")));
    }

    @Test
    void aFormat2EntryWithNoAgentIsRefused() throws Exception {
        long now = java.time.Instant.now().getEpochSecond();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("v", 2);
        body.put("ws", WS);
        body.put("sid", SESSION);
        body.put("chain", List.of(Map.of("s", "plan")));
        body.put("iat", now);
        body.put("exp", now + 900);

        assertThat(signer.verify(signed(body)).reason()).isEqualTo("malformed");
    }

    // ------------------------------------------------------------------ tokens by hand

    private static Map<?, ?> payload(String token) throws Exception {
        return JsonMapper.instance().readValue(Base64.getUrlDecoder().decode(token.substring(0, token.indexOf('.'))),
                Map.class);
    }

    /** A token as a 1.8.3 pod signed it: format 1, entries as {@code agent::skill} strings. */
    private static String v1Token(List<String> entries, long iat, long exp) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("v", 1);
        body.put("ws", WS);
        body.put("sid", SESSION);
        body.put("chain", entries);
        body.put("iat", iat);
        body.put("exp", exp);
        return signed(body);
    }

    private static String signed(Map<String, Object> body) throws Exception {
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        String payload = encoder.encodeToString(JsonMapper.instance().writeValueAsBytes(body));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return payload + "." + encoder.encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.US_ASCII)));
    }
}
