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
package com.dvarahq.a2a.core.filter;

import com.dvarahq.a2a.core.A2aMethods.Method;
import com.dvarahq.a2a.core.wire.A2aWire;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.pii.PiiAction;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.fasterxml.jackson.core.type.TypeReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * The PII scan covers every A2A v1.0 part kind exactly as it covers v0.3: it reads the internal form, so a
 * 1.0 part is scanned because it was translated, not because the scan learned a second shape. Request side (what the
 * peer is sent) and response side (what the caller is sent), with the forwarded body written back at 1.0.
 */
class A2aV1PartGovernanceTest {

    /** REDACT "SECRET"; BLOCK on "BLOCKME". */
    private static final PiiEnforcer FAKE = new PiiEnforcer() {
        @Override public ChatRequest enforceRequest(ChatRequest r, String t) { return r; }
        @Override public ChatResponse enforceResponse(ChatResponse r, String t) { return r; }
        @Override public ChatRequest stripForCache(ChatRequest r, String t) { return r; }
        @Override public String enforceResponseBlob(String content, String workspaceId) {
            return enforceBlob(content, workspaceId);
        }
        @Override public String enforceBlob(String content, String workspaceId) {
            if (content.contains("BLOCKME")) {
                throw new GatewayException("PII_DETECTED", "blocked");
            }
            return content.replace("SECRET", "[REDACTED]");
        }
        @Override public PiiAction resolvedAction(String workspaceId) { return PiiAction.REDACT; }
    };

    private final A2aPiiFilter filter = new A2aPiiFilter(FAKE, mock(A2aAuditWriter.class));

    private static Map<String, Object> json(String text) {
        try {
            return JsonMapper.instance().readValue(text, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static A2aRequest v1Hop(String paramsJson) {
        Map<String, Object> internal = A2aWire.decodeParams(Method.SEND_MESSAGE, "1.0", json(paramsJson));
        return A2aRequest.builder().workspaceId("w1").targetAgentId("a").operation("message/send")
                .protocolVersion("1.0").params(internal).build();
    }

    /** Every v1.0 part kind that carries readable content is enforced on the way to the peer. */
    @Test
    void everyV1PartKindIsEnforcedBeforeThePeerSeesIt() {
        A2aRequest hop = v1Hop("""
                {"message":{"messageId":"m1","role":"ROLE_USER","parts":[
                  {"text":"card SECRET"},
                  {"data":{"customer":{"note":"SECRET"},"tags":["SECRET",3]}},
                  {"data":"bare SECRET"},
                  {"raw":"U0VDUkVU","mediaType":"application/octet-stream"},
                  {"url":"https://files.example/x.pdf"}]}}""");
        AtomicReference<Map<String, Object>> sent = new AtomicReference<>();

        A2aResponse response = filter.filter(hop, r -> {
            // what the connector would write for a 1.0 peer, from the params the scan left
            sent.set(A2aWire.encodeParams(Method.SEND_MESSAGE, "1.0", "1.0", r.getParams()));
            return A2aResponse.builder().httpStatus(200).build();
        });

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(hop.getPiiAction()).isEqualTo("REDACT");
        assertThat(sent.get()).isEqualTo(json("""
                {"message":{"messageId":"m1","role":"ROLE_USER","parts":[
                  {"text":"card [REDACTED]"},
                  {"data":{"customer":{"note":"[REDACTED]"},"tags":["[REDACTED]",3]}},
                  {"data":"bare [REDACTED]"},
                  {"raw":"U0VDUkVU","mediaType":"application/octet-stream"},
                  {"url":"https://files.example/x.pdf"}]}}"""));
    }

    /** BLOCK in any part with content refuses the hop: the peer is never called. */
    @ParameterizedTest
    @ValueSource(strings = {"{\"text\":\"BLOCKME\"}", "{\"data\":{\"a\":[\"BLOCKME\"]}}", "{\"data\":\"BLOCKME\"}"})
    void aBlockingValueInAnyV1PartKindRefusesTheHop(String part) {
        A2aRequest hop = v1Hop("""
                {"message":{"messageId":"m1","role":"ROLE_USER","parts":[%s]}}""".formatted(part));
        boolean[] called = {false};

        A2aResponse response = filter.filter(hop, r -> {
            called[0] = true;
            return A2aResponse.builder().httpStatus(200).build();
        });

        assertThat(called[0]).isFalse();
        assertThat(response.getErrorCode()).isEqualTo("A2A_PII_DETECTED");
    }

    /** A v0.3 data part is scanned too now: only text parts were, at either version. */
    @Test
    void aV03DataPartIsEnforcedOnTheWayToThePeer() {
        Map<String, Object> params = A2aWire.decodeParams(Method.SEND_MESSAGE, "0.3", json("""
                {"message":{"role":"user","parts":[{"kind":"data","data":{"ssn":"SECRET"}}]}}"""));
        A2aRequest hop = A2aRequest.builder().workspaceId("w1").targetAgentId("a").params(params).build();

        filter.filter(hop, r -> A2aResponse.builder().httpStatus(200).build());

        assertThat(hop.getParams().toString()).contains("[REDACTED]").doesNotContain("SECRET");
    }

    /** The peer's 1.0 answer is read into the internal form, enforced there, and written back at 1.0. */
    @Test
    void aV1AnswerIsEnforcedInEveryPartKindBeforeTheCallerSeesIt() {
        A2aRequest hop = v1Hop("""
                {"message":{"messageId":"m1","role":"ROLE_USER","parts":[{"text":"hi"}]}}""");
        Map<String, Object> answer = A2aWire.decodeResult(Method.SEND_MESSAGE, "1.0", json("""
                {"task":{"id":"t1","status":{"state":"TASK_STATE_COMPLETED",
                  "message":{"messageId":"s1","role":"ROLE_AGENT","parts":[{"text":"done SECRET"}]}},
                  "artifacts":[{"artifactId":"a1","parts":[{"data":{"row":"SECRET"}},{"text":"SECRET"}]}]}}"""));

        A2aResponse response = filter.filter(hop, r -> A2aResponse.builder().httpStatus(200).body(answer).build());

        Object out = A2aWire.encodeResult(Method.SEND_MESSAGE, "1.0", "1.0", response.getBody());
        assertThat(response.isPiiInResponse()).isTrue();
        assertThat(out).isEqualTo(json("""
                {"task":{"id":"t1","status":{"state":"TASK_STATE_COMPLETED",
                  "message":{"messageId":"s1","role":"ROLE_AGENT","parts":[{"text":"done [REDACTED]"}]}},
                  "artifacts":[{"artifactId":"a1","parts":[{"data":{"row":"[REDACTED]"}},{"text":"[REDACTED]"}]}]}}"""));
    }
}
