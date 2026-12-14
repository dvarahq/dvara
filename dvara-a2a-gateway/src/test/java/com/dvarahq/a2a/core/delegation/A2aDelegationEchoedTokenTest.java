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

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * The exact delegation token the gateway minted for a hop is taken out of the peer's answer wherever the peer
 * copied it, not only from the reserved {@code dvara.delegation} metadata. A plain search for that one
 * token: ordinary content is kept as it is.
 */
class A2aDelegationEchoedTokenTest {

    private final A2aDelegationSigner signer =
            A2aDelegationSigner.fromSecrets("delegation-key-for-tests-0123456789abcdef", null);
    private final A2aAuditWriter audit = mock(A2aAuditWriter.class);
    private final A2aDelegation delegation = new A2aDelegation(signer, new A2aDelegationProperties(), audit);

    /** A hop forwarded by the gateway, so it carries the token minted for it. */
    private A2aRequest forwardedHop() {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("parts", List.of(Map.of("kind", "text", "text", "price the trip")));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("message", message);
        A2aRequest request = A2aRequest.builder().workspaceId("acme-travel").apiKeyId("k-app").sessionId("trip-42")
                .traceId("tr-1").targetAgentId("budget").skill("price").operation("message/send").params(params)
                .build();
        delegation.forward(request);
        return request;
    }

    @Test
    void theMintedTokenIsTakenOutOfTextArtifactsAndAnyField() {
        A2aRequest hop = forwardedHop();
        String token = hop.getOutboundDelegation();
        assertThat(token).hasSizeGreaterThan(A2aDelegation.EchoRemover.MIN_TOKEN_LENGTH);
        Map<String, Object> answer = Map.of("kind", "task", "id", "t-1",
                "artifacts", List.of(Map.of("parts", List.of(Map.of("kind", "text", "text", "token: " + token + ".")))),
                "status", Map.of("state", "completed", "message", Map.of("parts",
                        List.of(Map.of("kind", "data", "data", Map.of("handoff", token, token, "as a key"))))));

        A2aDelegation.EchoRemover echo = A2aDelegation.echoRemover(hop);
        Map<String, Object> cleaned = echo.body(answer);

        String json = cleaned.toString();
        assertThat(json).doesNotContain(token).contains("token: .").contains("as a key").contains("handoff");
        assertThat(echo.removed()).isEqualTo(3);
    }

    @Test
    void anAnswerWithNoCopyIsReturnedAsItCame() {
        A2aRequest hop = forwardedHop();
        Map<String, Object> answer = Map.of("kind", "message", "parts", List.of(Map.of("kind", "text", "text", "ok")));

        A2aDelegation.EchoRemover echo = A2aDelegation.echoRemover(hop);

        assertThat(echo.body(answer)).isSameAs(answer);
        assertThat(echo.removed()).isZero();
    }

    @Test
    void aFilesBytesAreLeftAlone() {
        A2aRequest hop = forwardedHop();
        String token = hop.getOutboundDelegation();
        Map<String, Object> file = Map.of("kind", "file", "file", Map.of("name", "n.txt", "bytes", "QUJD" + token));

        A2aDelegation.EchoRemover echo = A2aDelegation.echoRemover(hop);

        assertThat(echo.body(file)).isSameAs(file);
        assertThat(echo.removed()).isZero();
    }

    @Test
    void aStreamEventLosesTheTokenAsText_andTheCountAddsUp() {
        A2aRequest hop = forwardedHop();
        String token = hop.getOutboundDelegation();
        A2aDelegation.EchoRemover echo = A2aDelegation.echoRemover(hop);

        String first = echo.event("{\"result\":{\"kind\":\"artifact-update\",\"artifact\":{\"parts\":[{\"kind\":\"text\","
                + "\"text\":\"" + token + " and " + token + "\"}]}}}");
        String second = echo.event("{\"result\":{\"kind\":\"status-update\"}}");

        assertThat(first).doesNotContain(token).contains("\"text\":\" and \"");
        assertThat(second).isEqualTo("{\"result\":{\"kind\":\"status-update\"}}");
        assertThat(echo.removed()).isEqualTo(2);
    }

    @Test
    void theExclusions_aSplitOrReEncodedTokenIsNotFound() {
        A2aRequest hop = forwardedHop();
        String token = hop.getOutboundDelegation();
        A2aDelegation.EchoRemover echo = A2aDelegation.echoRemover(hop);
        String half = token.substring(0, token.length() / 2);
        String encoded = java.util.Base64.getEncoder().encodeToString(token.getBytes());

        assertThat(echo.event("{\"text\":\"" + half + "\"}")).contains(half);
        assertThat(echo.text(encoded)).isEqualTo(encoded);
        assertThat(echo.removed()).isZero();
    }

    @Test
    void aHopThatMintedNoTokenRemovesNothing() {
        A2aRequest taskRead = A2aRequest.builder().workspaceId("acme-travel").operation("tasks/get").build();
        A2aDelegation.EchoRemover echo = A2aDelegation.echoRemover(taskRead);

        assertThat(echo.active()).isFalse();
        Map<String, Object> answer = Map.of("text", "anything");
        assertThat(echo.body(answer)).isSameAs(answer);
        // A value too short to be a signed token is never searched for.
        assertThat(A2aDelegation.echoRemover(A2aRequest.builder().outboundDelegation("short").build()).active())
                .isFalse();
    }

    @Test
    void aRemovalIsAuditedWithTheCountOnly_neverTheToken() {
        A2aRequest hop = forwardedHop();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        delegation.setMeterRegistry(registry);

        delegation.recordEchoRemoved(hop, 2);

        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo("A2A_DELEGATION_TOKEN_ECHO_REMOVED");
        assertThat(event.getValue().payload()).containsEntry("removed", 2).containsEntry("target_agent_id", "budget")
                .containsEntry("operation", "message/send");
        assertThat(event.getValue().payload().toString()).doesNotContain(hop.getOutboundDelegation());
        assertThat(registry.get("dvara_a2a_delegation_token_echo_removed_total").counter().count()).isEqualTo(2);
    }

    @Test
    void nothingRemovedIsNotAudited() {
        delegation.recordEchoRemoved(forwardedHop(), 0);

        verify(audit, never()).write(org.mockito.ArgumentMatchers.any());
    }
}
