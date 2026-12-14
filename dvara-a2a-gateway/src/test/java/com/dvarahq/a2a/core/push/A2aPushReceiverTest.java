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
package com.dvarahq.a2a.core.push;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aEndpointTransport;
import com.dvarahq.gateway.core.a2a.A2aHopRecord;
import com.dvarahq.gateway.core.a2a.A2aHopRepository;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.Ed25519Signer;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.OctetKeyPair;
import com.nimbusds.jose.jwk.gen.OctetKeyPairGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A push notification is checked, scanned, recorded and only then delivered to the workspace. */
class A2aPushReceiverTest {

    private static final String SECRET = "test-only-audit-secret-for-the-push-receiver-test";
    private static final String NOTIFICATION = """
            {"id":"task-1","contextId":"ctx-1","status":{"state":"completed","message":{"role":"agent",
             "parts":[{"kind":"text","text":"Done. The customer's SSN is 123-45-6789."}]}}}""";

    private final A2aPushCallbacks callbacks = A2aPushCallbacks.fromAuditSecret(SECRET);
    private final A2aPushProperties properties = new A2aPushProperties();
    private final A2aAgentRepository agents = mock(A2aAgentRepository.class);
    private final A2aAuditWriter audit = mock(A2aAuditWriter.class);
    private final A2aHopRepository hops = mock(A2aHopRepository.class);
    private final List<String> delivered = new ArrayList<>();
    private boolean webhookUp = true;
    private String piiMode = "REDACT";
    private A2aAgent agent;
    private A2aPushReceiver receiver;

    private final PiiEnforcer pii = new PiiEnforcer() {
        @Override public ChatRequest enforceRequest(ChatRequest r, String t) { return r; }
        @Override public ChatResponse enforceResponse(ChatResponse r, String t) { return r; }
        @Override public ChatRequest stripForCache(ChatRequest r, String t) { return r; }
        @Override public String enforceBlob(String content, String workspaceId) { return enforceResponseBlob(content, workspaceId); }
        @Override public String enforceResponseBlob(String content, String workspaceId) {
            if (!content.contains("123-45-6789")) {
                return content;
            }
            if ("BLOCK".equals(piiMode)) {
                throw new GatewayException("PII_DETECTED", "blocked");
            }
            return content.replace("123-45-6789", "[REDACTED_SSN]");
        }
    };

    @BeforeEach
    void setUp() {
        agent = A2aAgent.builder().agentId("peer").workspaceId("ws-1").status(A2aAgentStatus.ACTIVE).build();
        when(agents.findByAgentIdAndWorkspaceId("peer", "ws-1")).thenAnswer(i -> Optional.of(agent));
        A2aPushDelivery delivery = new A2aPushDelivery(null, properties, A2aEndpointTransport.httpsOnly()) {
            @Override
            public Outcome deliver(A2aPushCallbacks.Callback callback, String body) {
                if (!webhookUp) {
                    return new Outcome(false, 503, 3, "webhook answered 503");
                }
                delivered.add(body);
                return new Outcome(true, 200, 1, null);
            }
        };
        receiver = new A2aPushReceiver(callbacks, properties, agents, pii, audit, hops, delivery);
    }

    private String seal(String taskId, Instant expires) {
        return callbacks.seal(new A2aPushCallbacks.Callback("cb-1", "ws-1", "peer", taskId,
                "https://hooks.example.com/x", "client-token", null, List.of(), expires));
    }

    private String seal() {
        return seal("task-1", Instant.now().plusSeconds(3600));
    }

    private A2aPushReceiver.Answer post(String sealed, String token, String authorization, String body) {
        return receiver.receive("peer", sealed, token, authorization, body.getBytes(StandardCharsets.UTF_8));
    }

    private List<AuditEvent> events() {
        ArgumentCaptor<AuditEvent> c = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(c.capture());
        return c.getAllValues();
    }

    @Test
    void aNotificationIsRedactedRecordedAndDelivered() {
        String sealed = seal();
        A2aPushReceiver.Answer answer = post(sealed, callbacks.peerToken(sealed), null, NOTIFICATION);

        assertThat(answer.status()).isEqualTo(200);
        assertThat(delivered).singleElement().asString()
                .contains("[REDACTED_SSN]").doesNotContain("123-45-6789");
        AuditEvent event = events().getLast();
        assertThat(event.eventType()).isEqualTo("A2A_PUSH_NOTIFICATION");
        assertThat(event.workspaceId()).isEqualTo("ws-1");
        assertThat(event.payload()).containsEntry("outcome", "delivered").containsEntry("pii_action", "REDACT")
                .containsEntry("task_id", "task-1").containsEntry("sender_verification", "token");
        ArgumentCaptor<A2aHopRecord> hop = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops).save(hop.capture());
        assertThat(hop.getValue().getOperation()).isEqualTo("push/notification");
        assertThat(hop.getValue().getHttpStatus()).isEqualTo(200);
        assertThat(hop.getValue().isPiiInResponse()).isTrue();
        assertThat(hop.getValue().getContextId()).isEqualTo("ctx-1");
        // An inbound notification sends no stored credential to anyone: the peer's token is not fingerprinted
        assertThat(hop.getValue().getCredentialFingerprint()).isNull();
        assertThat(hop.getValue().getAuthScheme()).isNull();
    }

    @Test
    void withoutThePeersTokenNothingIsDelivered() {
        String sealed = seal();
        assertThat(post(sealed, null, null, NOTIFICATION).status()).isEqualTo(401);
        assertThat(post(sealed, "a-guess", null, NOTIFICATION).errorCode()).isEqualTo("A2A_PUSH_SENDER_INVALID");
        assertThat(delivered).isEmpty();
        assertThat(events().getLast().payload()).containsEntry("outcome", "refused");
    }

    @Test
    void aCallbackTheGatewayDidNotSealIsUnknown() {
        String sealed = seal();
        String changed = sealed.substring(0, sealed.length() - 2) + (sealed.endsWith("AA") ? "BB" : "AA");
        assertThat(post(changed, callbacks.peerToken(changed), null, NOTIFICATION).status()).isEqualTo(404);
        assertThat(receiver.receive("another-agent", sealed, callbacks.peerToken(sealed), null,
                NOTIFICATION.getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(404);
        assertThat(delivered).isEmpty();
    }

    @Test
    void anExpiredCallbackIsGone() {
        String sealed = seal("task-1", Instant.now().minusSeconds(1));
        assertThat(post(sealed, callbacks.peerToken(sealed), null, NOTIFICATION).status()).isEqualTo(410);
        assertThat(delivered).isEmpty();
    }

    @Test
    void aNotificationForAnotherTaskIsRefused() {
        String sealed = seal("task-other", Instant.now().plusSeconds(3600));
        assertThat(post(sealed, callbacks.peerToken(sealed), null, NOTIFICATION).errorCode())
                .isEqualTo("A2A_PUSH_TASK_MISMATCH");
        assertThat(delivered).isEmpty();
    }

    @Test
    void anAgentNoLongerActiveGetsNothingDelivered() {
        agent.setStatus(A2aAgentStatus.DISABLED);
        String sealed = seal();
        assertThat(post(sealed, callbacks.peerToken(sealed), null, NOTIFICATION).status()).isEqualTo(410);
        assertThat(delivered).isEmpty();
    }

    @Test
    void blockedPiiIsWithheldAndAnsweredSoThePeerDoesNotResend() {
        piiMode = "BLOCK";
        String sealed = seal();
        A2aPushReceiver.Answer answer = post(sealed, callbacks.peerToken(sealed), null, NOTIFICATION);

        assertThat(answer.status()).isEqualTo(200);
        assertThat(delivered).isEmpty();
        assertThat(events().getLast().payload()).containsEntry("outcome", "withheld").containsEntry("pii_action", "BLOCK");
        ArgumentCaptor<A2aHopRecord> hop = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops).save(hop.capture());
        assertThat(hop.getValue().getErrorCode()).isEqualTo("A2A_PII_DETECTED");
    }

    @Test
    void aRepeatIsNotDeliveredTwice() {
        String sealed = seal();
        post(sealed, callbacks.peerToken(sealed), null, NOTIFICATION);
        A2aPushReceiver.Answer again = post(sealed, callbacks.peerToken(sealed), null, NOTIFICATION);

        assertThat(again.status()).isEqualTo(200);
        assertThat(delivered).hasSize(1);
        assertThat(events().getLast().payload()).containsEntry("outcome", "duplicate");
    }

    /**
     * A notification whose hop row the spool cannot keep is not acknowledged, and is not taken for a duplicate
     * when the peer sends it again: the resend is delivered and recorded.
     */
    @Test
    void aNotificationWhoseHopRowCannotBeKeptIsNotAcknowledgedAndItsResendIsRecorded() {
        org.mockito.Mockito.doThrow(new com.dvarahq.gateway.core.localstore.RecordNotKeptException("spool full", null))
                .doNothing().when(hops).save(org.mockito.ArgumentMatchers.any());
        String sealed = seal();

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> post(sealed, callbacks.peerToken(sealed), null, NOTIFICATION))
                .isInstanceOf(com.dvarahq.gateway.core.localstore.RecordNotKeptException.class);

        A2aPushReceiver.Answer resent = post(sealed, callbacks.peerToken(sealed), null, NOTIFICATION);
        assertThat(resent.status()).isEqualTo(200);
        assertThat(events().getLast().payload()).containsEntry("outcome", "delivered");
        verify(hops, org.mockito.Mockito.times(2)).save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void aFailedDeliveryIsA502AndTheRetryIsDelivered() {
        webhookUp = false;
        String sealed = seal();
        A2aPushReceiver.Answer failed = post(sealed, callbacks.peerToken(sealed), null, NOTIFICATION);
        assertThat(failed.status()).isEqualTo(502);
        assertThat(failed.errorCode()).isEqualTo("A2A_PUSH_DELIVERY_FAILED");
        assertThat(events().getLast().payload()).containsEntry("outcome", "delivery_failed");

        webhookUp = true;
        assertThat(post(sealed, callbacks.peerToken(sealed), null, NOTIFICATION).status()).isEqualTo(200);
        assertThat(delivered).hasSize(1);
    }

    @Test
    void anAgentWithAPinnedKeyMustSignItsNotifications() throws Exception {
        OctetKeyPair key = new OctetKeyPairGenerator(Curve.Ed25519).generate();
        agent.setAgentPublicKey(key.toPublicJWK().toJSONString());
        String sealed = seal();
        String token = callbacks.peerToken(sealed);

        assertThat(post(sealed, token, null, NOTIFICATION).status()).as("no JWT").isEqualTo(401);
        assertThat(post(sealed, token, "Bearer " + jwt(key, Instant.now().minusSeconds(3600), "j-old"),
                NOTIFICATION).status()).as("a stale iat").isEqualTo(401);
        OctetKeyPair other = new OctetKeyPairGenerator(Curve.Ed25519).generate();
        assertThat(post(sealed, token, "Bearer " + jwt(other, Instant.now(), "j-other"), NOTIFICATION).status())
                .as("signed with another key").isEqualTo(401);
        assertThat(delivered).isEmpty();

        String good = "Bearer " + jwt(key, Instant.now(), "j-1");
        assertThat(post(sealed, token, good, NOTIFICATION).status()).isEqualTo(200);
        assertThat(events().getLast().payload()).containsEntry("sender_verification", "token+jwt");
        assertThat(post(sealed, token, good, NOTIFICATION).status()).isEqualTo(200);
        assertThat(delivered).as("the same jti is delivered once").hasSize(1);
    }

    private static String jwt(OctetKeyPair key, Instant issued, String jti) throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.EdDSA).build(),
                new JWTClaimsSet.Builder().issueTime(Date.from(issued)).jwtID(jti).build());
        jwt.sign(new Ed25519Signer(key));
        return jwt.serialize();
    }
    // ------------------------------------------------------------------ read at the agent's version, delivered at the caller's

    private String sealAt(String callerVersion, String peerVersion) {
        return callbacks.seal(new A2aPushCallbacks.Callback("cb-1", "ws-1", "peer", "task-1",
                "https://hooks.example.com/x", "client-token", null, List.of(), Instant.now().plusSeconds(3600),
                callerVersion, peerVersion));
    }

    /** §4.3.3: a 1.0 agent posts a StreamResponse; a 0.3 caller gets the 0.3 event, scanned, with its final flag. */
    @Test
    void aV1NotificationIsScannedAndDeliveredToAV03CallerInV03() {
        String sealed = sealAt("0.3", "1.0");
        A2aPushReceiver.Answer answer = post(sealed, callbacks.peerToken(sealed), null, """
                {"statusUpdate":{"taskId":"task-1","contextId":"ctx-1","status":{"state":"TASK_STATE_COMPLETED",
                 "message":{"messageId":"s1","role":"ROLE_AGENT","parts":[{"text":"SSN 123-45-6789"},
                   {"data":{"ssn":"123-45-6789"}}]}}}}""");

        assertThat(answer.status()).isEqualTo(200);
        assertThat(delivered).singleElement().asString()
                .contains("\"kind\":\"status-update\"").contains("\"state\":\"completed\"").contains("\"final\":true")
                .contains("\"role\":\"agent\"").doesNotContain("statusUpdate").doesNotContain("123-45-6789");
    }

    @Test
    void aV1NotificationReachesAV1CallerAsAStreamResponse() {
        String sealed = sealAt("1.0", "1.0");
        post(sealed, callbacks.peerToken(sealed), null, """
                {"task":{"id":"task-1","contextId":"ctx-1","status":{"state":"TASK_STATE_WORKING"}}}""");

        assertThat(delivered).singleElement().asString()
                .isEqualTo("{\"task\":{\"id\":\"task-1\",\"contextId\":\"ctx-1\",\"status\":{\"state\":\"TASK_STATE_WORKING\"}}}");
    }

    /** A notification in a shape the gateway does not know is refused: never relayed unscanned. */
    @Test
    void aNotificationWithAnUnknownPartIsRefusedNotRelayed() {
        String sealed = sealAt("1.0", "1.0");
        A2aPushReceiver.Answer answer = post(sealed, callbacks.peerToken(sealed), null, """
                {"statusUpdate":{"taskId":"task-1","status":{"state":"TASK_STATE_WORKING",
                 "message":{"messageId":"s1","role":"ROLE_AGENT","parts":[{"image":"aGk="}]}}}}""");

        assertThat(answer.status()).isEqualTo(400);
        assertThat(answer.errorCode()).isEqualTo("A2A_PUSH_INVALID");
        assertThat(answer.message()).contains("unknown member image");
        assertThat(delivered).isEmpty();
    }

    /** A callback sealed names no versions: both sides are read as 0.3, as before. */
    @Test
    void aCallbackWithNoVersionsIsReadAs03() {
        String sealed = seal();
        assertThat(callbacks.open(sealed).callerVersion()).isNull();
        post(sealed, callbacks.peerToken(sealed), null, NOTIFICATION);
        assertThat(delivered).singleElement().asString().contains("\"state\":\"completed\"");
    }
}
