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

import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.pii.PiiAction;
import com.dvarahq.core.pii.PiiEnforcer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class A2aPiiFilterTest {

    /** Fake enforcer: REDACT "SECRET"; BLOCK (throw PII_DETECTED) on "BLOCKME". */
    private static final PiiEnforcer FAKE = new PiiEnforcer() {
        @Override public ChatRequest enforceRequest(ChatRequest r, String t) { return r; }
        @Override public ChatResponse enforceResponse(ChatResponse r, String t) { return r; }
        @Override public ChatRequest stripForCache(ChatRequest r, String t) { return r; }
        // Explicit here so this fake exercises REDACT; the 1.x interface defaults remain intact for
        // binary/source compatibility.
        @Override public String enforceResponseBlob(String content, String workspaceId) {
            return enforceBlob(content, workspaceId);
        }
        @Override public java.util.List<com.dvarahq.core.pii.PiiEdit> enforceResponseEdits(
                String content, String workspaceId) {
            String out = enforceResponseBlob(content, workspaceId);
            return out.equals(content) ? java.util.List.of()
                    : java.util.List.of(new com.dvarahq.core.pii.PiiEdit(0, content.length(), out));
        }
        @Override public String enforceBlob(String content, String workspaceId) {
            if (content.contains("BLOCKME")) {
                throw new GatewayException("PII_DETECTED", "blocked");
            }
            return content.replace("SECRET", "[REDACTED]");
        }
        // A fake that rewrites text has to say which action did it. The interface default is
        // LOG, the reading that asserts least, so leaving this out made the fake claim it had passed
        // the request through untouched while handing back redacted text.
        @Override public PiiAction resolvedAction(String workspaceId) { return PiiAction.REDACT; }
    };

    private final A2aAuditWriter auditWriter = mock(A2aAuditWriter.class);
    private final A2aPiiFilter filter = new A2aPiiFilter(FAKE, auditWriter);
    private final A2aFilterChain terminal = req -> A2aResponse.builder().httpStatus(200).build();

    private static A2aRequest hopWithText(String text) {
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("kind", "text");
        part.put("text", text);
        List<Object> parts = new ArrayList<>();
        parts.add(part);
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("parts", parts);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("message", message);
        return A2aRequest.builder().workspaceId("t1").targetAgentId("a").params(params).build();
    }

    @SuppressWarnings("unchecked")
    private static String partText(A2aRequest request) {
        Map<String, Object> message = (Map<String, Object>) request.getParams().get("message");
        List<Map<String, Object>> parts = (List<Map<String, Object>>) message.get("parts");
        return (String) parts.get(0).get("text");
    }

    @Test
    void unserializableReply_isWithheldRatherThanForwardedUnscanned() {
        // The streaming guard made the same claim about malformed events and it was wrong there too
        //: a body that will not serialize is a body NOBODY SCANNED, not a body known to be
        // empty. Skipping the scan and returning it hands the caller the peer's reply with whatever
        // is in it, which is the outcome the response side exists to prevent.
        //
        // Both passes are lost together, not just the BLOCK one: serialization throws on the first
        // line of the try, so the rewrite that would have redacted never runs either.
        Map<String, Object> cyclic = new LinkedHashMap<>();
        cyclic.put("self", cyclic);
        A2aFilterChain peer = req -> A2aResponse.builder().httpStatus(200).body(cyclic).build();

        A2aResponse out = filter.filter(hopWithText("hello"), peer);

        assertThat(out.getHttpStatus()).isEqualTo(502);
        assertThat(out.getErrorCode()).isEqualTo("A2A_PII_ENFORCEMENT_FAILED");
        assertThat(out.getBody()).isNotSameAs(cyclic);
    }

    @Test
    void rewritesPiiInThePeerReply_ratherThanOnlyFlaggingIt() {
        // The response side serialized the body, enforced over the string and discarded the result
        //. BLOCK worked because it throws; REDACT and TOKENIZE set piiInResponse=true and
        // handed the caller the peer's reply with the value still in it — a flag saying the data
        // was found, attached to the data.
        A2aRequest request = hopWithText("hello");
        // The real A2A reply shape: a message whose prose lives in parts[].text. Rewriting every
        // string in the body indiscriminately would also rewrite ids, URLs and enum values, so the
        // walk targets the field the protocol puts text in.
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("kind", "text");
        part.put("text", "peer says SECRET here");
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("parts", new ArrayList<>(List.of(part)));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("result", message);

        A2aResponse response = filter.filter(request,
                req -> A2aResponse.builder().httpStatus(200).body(body).build());

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(response.getBody().toString())
                .as("the value must be gone from the body the caller receives")
                .doesNotContain("SECRET")
                .contains("[REDACTED]");
        assertThat(response.isPiiInResponse()).isTrue();
    }

    @Test
    void redactsOutboundPii_inForwardedParams() {
        A2aRequest request = hopWithText("my SECRET token");
        A2aResponse response = filter.filter(request, terminal);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(partText(request)).isEqualTo("my [REDACTED] token");
        assertThat(request.getPiiAction()).isEqualTo("REDACT");

        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo("A2A_PII_DETECTED");
        assertThat(event.getValue().payload()).containsEntry("action", "REDACT").containsEntry("side", "request");
    }

    @Test
    void blocksOutboundPii_returns400_andEmitsAudit() {
        A2aResponse response = filter.filter(hopWithText("please BLOCKME now"), terminal);
        assertThat(response.getHttpStatus()).isEqualTo(400);
        assertThat(response.getErrorCode()).isEqualTo("A2A_PII_DETECTED");

        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo("A2A_PII_DETECTED");
        assertThat(event.getValue().payload()).containsEntry("action", "BLOCK").containsEntry("side", "request");
    }

    @Test
    void cleanMessage_passesThroughUnchanged_noAudit() {
        A2aRequest request = hopWithText("hello there");
        A2aResponse response = filter.filter(request, terminal);
        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(partText(request)).isEqualTo("hello there");
        assertThat(request.getPiiAction()).isNull();
        verify(auditWriter, never()).write(org.mockito.ArgumentMatchers.any());
    }
}
