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

import com.dvarahq.a2a.core.A2aErrors;
import com.dvarahq.a2a.core.audit.A2aAuditEvents;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.id.Ids;
import com.dvarahq.a2a.core.streaming.A2aStreamText;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.util.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A2A filter (order 500) that enforces the workspace's PII policy on a hop's message.
 * Reuses the <b>shared</b> {@link PiiEnforcer} (the detector is shared infra; the A2A plane
 * owns the enforcement point) via {@code enforceBlob} — BLOCK / REDACT / TOKENIZE / LOG per workspace config.
 *
 * <p><b>Request side (primary):</b> each outbound text message part in the JSON-RPC
 * {@code params.message.parts} is enforced; REDACT rewrites the forwarded text, BLOCK rejects
 * the hop with {@code A2A_PII_DETECTED} (so workspace PII never reaches the peer). <b>Response
 * side:</b> the peer's reply is scanned; BLOCK returns the error instead of leaking PII to the
 * caller. Structured response bodies are rewritten in place since REDACT and TOKENIZE
 * both remove the value irreversibly on the way out.</p>
 */
public class A2aPiiFilter implements A2aFilter {

    private static final Logger log = LoggerFactory.getLogger(A2aPiiFilter.class);

    private final PiiEnforcer piiEnforcer;
    private final A2aAuditWriter auditWriter;

    public A2aPiiFilter(PiiEnforcer piiEnforcer, A2aAuditWriter auditWriter) {
        this.piiEnforcer = piiEnforcer;
        this.auditWriter = auditWriter;
    }

    @Override
    @SuppressWarnings("unchecked")
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        String workspaceId = request.getWorkspaceId();

        // --- Request side: enforce over each outbound text part (the forwarded params). ---
        try {
            List<Map<String, Object>> parts = messageParts(request.getParams());
            // A data part carries readable content too, at both versions: its strings are enforced like
            // text. The parts are the internal form, so a v1.0 data part (any JSON value) is one of these.
            if (A2aStreamText.rewriteData(request.getParams() == null ? null
                    : request.getParams().get("message"), t -> piiEnforcer.enforceBlob(t, workspaceId))) {
                request.setPiiAction(piiEnforcer.resolvedAction(workspaceId).name());
            }
            for (Map<String, Object> part : parts) {
                Object text = part.get("text");
                if (text instanceof String s && !s.isEmpty()) {
                    String enforced = piiEnforcer.enforceBlob(s, workspaceId);
                    if (!s.equals(enforced)) {
                        part.put("text", enforced);
                        // The action the workspace actually configured, not a hard-coded "REDACT"
                        //. enforceBlob reports that the text changed, not how — and after
                        // the split those are different claims: REDACT says the value is gone,
                        // TOKENIZE says it is recoverable by a key holder. Recording the first when
                        // the second happened puts the opposite of the truth in the audit chain.
                        request.setPiiAction(piiEnforcer.resolvedAction(workspaceId).name());
                    }
                }
            }
            String applied = request.getPiiAction();
            if (applied != null && !"BLOCK".equals(applied)) {
                emit(request, applied, "request");
            }
        } catch (GatewayException e) {
            if ("PII_DETECTED".equals(e.getCode())) {
                request.setPiiAction("BLOCK");
                emit(request, "BLOCK", "request");
                return A2aErrors.error(400, "A2A_PII_DETECTED", "Request blocked: PII detected in message");
            }
            throw e;
        }

        A2aResponse response = chain.doFilter(request);

        // --- Response side: BLOCK protects the caller from PII in the peer's reply. ---
        if (response != null && response.getHttpStatus() >= 200 && response.getHttpStatus() < 300
                && response.getBody() != null && !response.getBody().isEmpty()) {
            try {
                // Two passes, and they answer different questions.
                //
                // The first is the BLOCK decision, over the WHOLE serialized body. Its result is
                // discarded on purpose — it exists to throw. Narrowing it to the parts the second
                // pass rewrites would quietly shrink what BLOCK refuses over, and a workspace that
                // chose BLOCK asked for the broad reading.
                String bodyText = JsonMapper.instance().writeValueAsString(response.getBody());
                piiEnforcer.enforceResponseBlob(bodyText, workspaceId); // throws on BLOCK
                // The second actually rewrites. Until now only the first ran, so BLOCK worked and
                // REDACT and TOKENIZE set a flag saying PII was found while handing the caller the
                // peer's reply with the value still in it — a label on the data, not a removal.
                //
                // enforceResponseBlob, not enforceBlob: outbound text is removed irreversibly or
                // refused, never tokenized, so running the enforcer twice writes nothing
                // and cannot mint a token that is then discarded. A2aStreamText.rewrite walks
                // parts[].text wherever it appears — message, task history, artifacts — which is
                // where an A2A reply carries its prose.
                if (A2aStreamText.rewrite(response.getBody(),
                        t -> piiEnforcer.enforceResponseBlob(t, workspaceId))) {
                    response.setPiiInResponse(true);
                }
                // And every string in a data part, which the rewrite above does not reach.
                if (A2aStreamText.rewriteData(response.getBody(),
                        t -> piiEnforcer.enforceResponseBlob(t, workspaceId))) {
                    response.setPiiInResponse(true);
                }
            } catch (GatewayException e) {
                if ("PII_DETECTED".equals(e.getCode())) {
                    emit(request, "BLOCK", "response");
                    return A2aErrors.error(400, "A2A_PII_DETECTED", "Response blocked: PII detected in peer reply");
                }
                throw e;
            } catch (com.fasterxml.jackson.core.JacksonException e) {
                // This said "a body that will not serialize carries no text the enforcer could have
                // acted on, so forwarding it withholds nothing", and returned the peer's reply. That
                // is the same assumption the streaming guard made about malformed events and it is
                // wrong for the same reason: a body nobody could serialize is a body nobody
                // SCANNED, not one known to be empty.
                //
                // Both passes are lost together, not only the BLOCK one — serialization throws on
                // the first line of the try, so the rewrite that would have redacted never runs
                // either. A peer reply full of personal data reached the caller untouched.
                log.warn("A2A response could not be serialized and so could not be scanned for "
                                + "workspace {}; withholding rather than forwarding it unscanned: {}",
                        workspaceId, e.getMessage());
                return A2aErrors.error(502, "A2A_PII_ENFORCEMENT_FAILED",
                        "Response withheld: PII enforcement could not be completed");
            } catch (RuntimeException e) {
                // Everything else — a detector fault, an audit outage, a failure inside the rewrite
                // — used to be logged here and the ORIGINAL response returned, which turned any
                // enforcement failure into an unenforced reply. The caller receives a refusal
                // instead: a scan that could not run is not the same as a scan that found nothing.
                log.warn("A2A response PII enforcement failed for workspace {}; refusing rather "
                        + "than forwarding an unenforced reply: {}", workspaceId, e.getMessage());
                return A2aErrors.error(502, "A2A_PII_ENFORCEMENT_FAILED",
                        "Response withheld: PII enforcement could not be completed");
            }
        }
        return response;
    }

    /** Best-effort {@code A2A_PII_DETECTED} audit — a failure here must never disturb the hop. */
    private void emit(A2aRequest request, String action, String side) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("action", action);
            payload.put("side", side);
            payload.put("source_agent_id", request.getSourceAgentId());
            payload.put("target_agent_id", request.getTargetAgentId());
            payload.put("session_id", request.getSessionId());
            payload.put("trace_id", request.getTraceId());
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(),
                    request.getWorkspaceId(), A2aAuditEvents.PII_DETECTED, payload));
        } catch (Exception e) {
            log.warn("Failed to write A2A_PII_DETECTED audit event: {}", e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> messageParts(Map<String, Object> params) {
        if (params != null && params.get("message") instanceof Map<?, ?> message
                && ((Map<String, Object>) message).get("parts") instanceof List<?> parts) {
            return (List<Map<String, Object>>) parts;
        }
        return List.of();
    }

    @Override
    public int order() {
        return 500;
    }
}
