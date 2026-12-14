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

import com.dvarahq.a2a.core.audit.A2aAuditEvents;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aHopRecord;
import com.dvarahq.gateway.core.a2a.A2aHopRepository;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.id.Ids;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The A2A plane's central audit + metering filter, order <b>410</b>: after the registry
 * filter (400) — so the target agent and its auth mode are resolved — but <b>before</b> the
 * governance filters (policy 450, PII 500, loop 525) and the connector (1000), so it wraps them
 * and observes every outcome:
 *
 * <ul>
 *   <li>{@code A2A_HOP_INTENT} — emitted before the hop is forwarded.</li>
 *   <li>{@code A2A_DELEGATION_RECORDED} — for DELEGATED-auth hops, the OBO token by fingerprint. A hop with a
 *       verifiable chain is recorded by the chain's check instead, and every event after that check carries
 *       the verified chain ({@code verified_delegation_*}).</li>
 *   <li>{@code A2A_SKILL_UNRESOLVED} — A control acted on the hop's missing or conflicting skill; written just
 *       before the outcome event.</li>
 *   <li>{@code A2A_HOP_RESULT} — on a non-error (2xx/3xx) returned response.</li>
 *   <li>{@code A2A_HOP_DENIED} — when a downstream governance filter rejects the hop, either by
 *       <b>returning a 4xx error response</b> (policy DENY, PII BLOCK) or by <b>throwing</b> a
 *       {@link GatewayException} (loop, session-kill). On a thrown rejection the event is written,
 *       then the exception is rethrown unchanged.</li>
 * </ul>
 *
 * <p>Every terminal outcome also writes one {@code a2a_hops} metering row. All audit/metering
 * writes are <b>best-effort</b> — a persistence failure logs a WARN and never disturbs the hop.
 * Pre-registry failures (auth, unknown agent) are out of scope here by design — no target agent is
 * resolved, so there is no governed hop to record.</p>
 */
public class A2aAuditFilter implements A2aFilter {

    private static final Logger log = LoggerFactory.getLogger(A2aAuditFilter.class);

    private final A2aAuditWriter auditWriter;
    private final A2aHopRepository hopRepository;
    private io.micrometer.core.instrument.MeterRegistry meterRegistry;

    public A2aAuditFilter(A2aAuditWriter auditWriter, A2aHopRepository hopRepository) {
        this.auditWriter = auditWriter;
        this.hopRepository = hopRepository;
    }

    @Override
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        String authMode = authMode(request);
        emit(A2aAuditEvents.HOP_INTENT, request, intentPayload(request, authMode));


        long start = System.currentTimeMillis();
        try {
            A2aResponse response = chain.doFilter(request);
            long latency = System.currentTimeMillis() - start;
            recordDelegation(request, authMode);   // After the credential filter (437) exchanged the token

            // A governance rejection surfaces two ways: a filter that THROWS (loop, session-kill —
            // handled below) or one that RETURNS a 4xx error response (policy DENY, PII BLOCK). Both
            // are denied outcomes; only a non-error response is a genuine HOP_RESULT.
            boolean denied = response == null || response.getHttpStatus() >= 400;
            String errorCode = response != null ? response.getErrorCode() : "A2A_NO_RESPONSE";

            Map<String, Object> p = intentPayload(request, authMode);
            p.put("http_status", response != null ? response.getHttpStatus() : 0);
            p.put("latency_ms", latency);
            p.put("policy_decision", request.getPolicyDecision());
            if (denied) {
                p.put("error_code", errorCode);
                // The JSON-RPC code the caller got: the class of the refusal whatever HTTP status carried it.
                p.put("rpc_code", com.dvarahq.a2a.core.A2aRpcErrors.rpcCodeOf(response, errorCode,
                        request.getOperation()));
                // The peer's own refusal, when it sent one: its code and its message.
                if (response != null && response.getUpstreamError() != null) {
                    String problem = com.dvarahq.a2a.core.A2aRpcErrors.peerProblem(response.getUpstreamError());
                    if (problem != null) {
                        p.put("upstream_code", problem);
                        String message = com.dvarahq.a2a.core.A2aRpcErrors.peerMessage(response.getUpstreamError());
                        if (message != null) {
                            p.put("upstream_message", message);
                        }
                    }
                }
            }
            emitSkillUnresolved(request, p);
            emit(denied ? A2aAuditEvents.HOP_DENIED : A2aAuditEvents.HOP_RESULT, request, p);

            recordHop(request, authMode, response, latency, denied, denied ? errorCode : null);
            return response;
        } catch (GatewayException e) {
            long latency = System.currentTimeMillis() - start;
            recordDelegation(request, authMode);

            Map<String, Object> p = intentPayload(request, authMode);
            p.put("error_code", e.getCode());
            p.put("rpc_code", com.dvarahq.a2a.core.A2aRpcErrors.rpcCode(e.getCode(), request.getOperation()));
            p.put("policy_decision", request.getPolicyDecision());
            emitSkillUnresolved(request, p);
            emit(A2aAuditEvents.HOP_DENIED, request, p);

            recordHop(request, authMode, null, latency, true, e.getCode());
            throw e;
        }
    }

    /**
     * {@code A2A_SKILL_UNRESOLVED} when a control acted on the hop's missing or conflicting skill, with the
     * hop's outcome fields. Written before the hop's own outcome event.
     */
    private void emitSkillUnresolved(A2aRequest request, Map<String, Object> outcome) {
        Map<String, Object> fields = A2aAuditEvents.skillUnresolvedFields(request);
        if (fields != null) {
            Map<String, Object> p = new LinkedHashMap<>(outcome);
            p.putAll(fields);
            emit(A2aAuditEvents.SKILL_UNRESOLVED, request, p);
        }
    }

    /**
     * A hop with a verifiable chain gets its record from the chain's check at 430, with the verified
     * digest; here only an on-behalf-of bearer token, which nothing verifies, is recorded, by fingerprint, with
     * whether it was exchanged or passed through. Written once the hop has run, because the exchange
     * happens at 437, after the caller check; a hop refused before it records no exchange.
     */
    private void recordDelegation(A2aRequest request, String authMode) {
        if ("DELEGATED".equals(authMode) && request.getDelegationChainHeader() == null) {
            Map<String, Object> p = intentPayload(request, authMode);
            if (request.getAgentCall() != null) {
                // The person comes from the runtime's verified agent-call field, already on the payload.
                p.put("delegation", com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationAudit.AGENT_CALL);
            } else {
                p.put("delegation", com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationAudit.UNVERIFIED);
                p.put("delegated_token_fingerprint", A2aAuditEvents.fingerprint(request.getDelegatedToken()));
                com.dvarahq.a2a.core.upstream.A2aDelegationRecord.stamp(p, request);   // Exchanged or passed through
            }
            emit(A2aAuditEvents.DELEGATION_RECORDED, request, p);
        }
    }

    private Map<String, Object> intentPayload(A2aRequest request, String authMode) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("source_agent_id", request.getSourceAgentId());
        p.put("target_agent_id", request.getTargetAgentId());
        p.put("skill", request.getSkill());
        p.put("operation", request.getOperation());
        p.put("principal", request.getPrincipal());
        if (request.getBusinessTaskId() != null) {
            p.put("business_task_id", request.getBusinessTaskId().toString());
            p.put("calling_agent", request.getCallingAgent());
        }
        p.put("api_key_id", request.getApiKeyId());
        p.put("auth_mode", authMode);
        com.dvarahq.a2a.core.upstream.A2aClientCertificates.stamp(p, request);   // Never the key
        p.put("session_id", request.getSessionId());
        p.put("trace_id", request.getTraceId());
        com.dvarahq.gateway.core.attribution.CallerAttribution.putOnAudit(p, request.getAttribution(), request.getSessionId());
        com.dvarahq.gateway.core.a2a.A2aTenants.stamp(p, request);
        com.dvarahq.a2a.core.A2aProtocolVersions.stamp(p, request);
        com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationAudit.stampProvenance(p, request);
        return p;
    }

    private void recordHop(A2aRequest request, String authMode, A2aResponse response,
                           long latency, boolean error, String errorCode) {
        try {
            A2aHopRecord hop = A2aHopRecord.builder()
                    .id(Ids.newId())
                    .workspaceId(request.getWorkspaceId())
                    .tags(request.recordedTags())
                    .sessionId(request.getSessionId())
                    // A2A contextId: prefer the peer's Task result, fall back to the inbound message.
                    .contextId(response != null && response.resultContextId() != null
                            ? response.resultContextId() : request.messageContextId())
                    .traceId(request.getTraceId())
                    .sourceAgentId(request.getSourceAgentId())
                    .targetAgentId(request.getTargetAgentId())
                    .skill(request.getSkill())
                    .operation(request.getOperation())
                    .principal(request.getPrincipal())
                    .apiKeyId(request.getApiKeyId())
                    .authMode(authMode)
                    .authScheme(com.dvarahq.gateway.core.a2a.A2aSecuritySchemes.schemeUsed(request))
                    .credentialFingerprint(
                            com.dvarahq.gateway.core.a2a.A2aSecuritySchemes.storedCredentialFingerprint(request))
                    .policyDecision(request.getPolicyDecision())
                    .httpStatus(response != null ? response.getHttpStatus() : 0)
                    .latencyMs(latency)
                    .responseBytes(response != null ? response.getResponseBytes() : 0)
                    .error(error)
                    .errorCode(errorCode)
                    // Set at all means detected and acted on, whichever action ran. The two names
                    // were listed literally here, so TOKENIZE recorded piiInRequest=false.
                    .piiInRequest(request.getPiiAction() != null)
                    .piiInResponse(response != null && response.isPiiInResponse())
                    .requestedTenant(com.dvarahq.gateway.core.a2a.A2aTenants.requested(request))
                    .peerTenant(com.dvarahq.gateway.core.a2a.A2aTenants.outbound(request.getResolvedAgent()))
                    .peerA2aVersion(com.dvarahq.a2a.core.A2aProtocolVersions.recordedPeerVersion(request.getResolvedAgent()))
                    .peerA2aBinding(com.dvarahq.a2a.core.A2aProtocolVersions.recordedPeerBinding(request.getResolvedAgent()))
                    .refusedBeforePeer(!request.isPeerReached())   // A hop refused before its peer is not counted
                    .timestamp(Instant.now())
                    // The hop's place in its delegation chain, when the guard ran.
                    .delegationDepth(request.getDelegationDepth())
                    .delegationChain(request.getDelegationDepth() == null ? null
                            : com.dvarahq.a2a.core.delegation.A2aDelegation.recordedChain(request))
                    .delegationWouldRefuse(request.getDelegationWouldRefuse())
                    .verifiedDelegation(request.getVerifiedDelegation())   // Null unless the chain verified
                    .build();
            com.dvarahq.a2a.core.upstream.A2aDelegationRecord.stamp(hop, request);
            com.dvarahq.a2a.core.A2aHopMetrics.hop(meterRegistry, hop);   // Q3-03-8
            hopRepository.save(hop);
        } catch (com.dvarahq.gateway.core.localstore.RecordNotKeptException e) {
            // The hop's row is on disk before the hop is answered, or the hop is answered with an error.
            throw e;
        } catch (Exception e) {
            log.warn("Failed to record A2A hop metering row (session={}): {}",
                    request.getSessionId(), e.getMessage());
        }
    }

    private void emit(String eventType, A2aRequest request, Map<String, Object> payload) {
        try {
            auditWriter.write(new AuditEvent(
                    Ids.newId(), Instant.now(), request.getWorkspaceId(), eventType, payload));
        } catch (Exception e) {
            log.warn("Failed to write A2A audit event {} (session={}): {}",
                    eventType, request.getSessionId(), e.getMessage());
        }
    }

    private static String authMode(A2aRequest request) {
        A2aAgent agent = request.getResolvedAgent();
        if (agent != null && agent.getAuthMode() != null) {
            return agent.getAuthMode().name();
        }
        return "STORED";
    }

    @Override
    public int order() {
        return 410;
    }

    /** Optional; without one the hop is still logged, only not counted. */
    public void setMeterRegistry(io.micrometer.core.instrument.MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }
}
