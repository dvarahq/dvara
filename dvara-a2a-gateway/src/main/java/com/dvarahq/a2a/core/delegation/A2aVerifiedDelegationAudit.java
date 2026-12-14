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

import com.dvarahq.a2a.core.audit.A2aAuditEvents;
import com.dvarahq.a2a.core.delegation.block.DelegationBlock;
import com.dvarahq.a2a.core.delegation.block.DelegationGrant;
import com.dvarahq.a2a.core.delegation.verify.VerifiedDelegation;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aVerifiedDelegation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Writes the verifiable delegation chain's outcome on the A2A plane's own audit chain (design
 * {@code docs/18_a2a_delegation_crypto_design.md} § 10). It is the {@link A2aVerifiedDelegationCheck.Listener}, so it
 * hears every hop that brought a chain, on every doorway ({@code message:send}, {@code message:stream}, the task
 * operations):
 *
 * <ul>
 *   <li>{@code A2A_DELEGATION_VERIFIED} — the chain verified and its grants admitted the hop: the chain digest, depth,
 *       version ({@code chain_version}), root issuer, leaf subject, audience, the leaf grants, the attenuation path (each block's grants, root first)
 *       and the block ids ({@code jti}).</li>
 *   <li>{@code A2A_DELEGATION_RECORDED} — then the hop's delegation record, with {@code delegation: verified} and the
 *       verified chain digest. A hop with an on-behalf-of bearer token still gets this event from its doorway, by
 *       fingerprint, with {@code delegation: unverified}.</li>
 *   <li>{@code A2A_DELEGATION_INVALID} — the chain was refused: the reason, and when the refusal came after the chain
 *       verified (a hop reason), its digest, depth, root issuer, leaf subject and audience. Before that the chain's
 *       claims are not trusted, so the event names it only by a fingerprint of the header.</li>
 * </ul>
 *
 * <p>No event carries the header, a block, a signature or the refusal's detail text: the chain is named by its digest
 * or a fingerprint, as the on-behalf-of token is ({@code docs/adr/MCP-AUDIT-KEEPS-NO-PAYLOAD.md}, the same rule).
 * Every write is best-effort, as the audit filter's are: a failure logs a warning and never changes the hop.
 *
 * <p>{@link #stampProvenance} puts the verified chain on every later event of the hop (the outcome event, the stream
 * summary, the task operation's event), so the hop's own record says which authority it ran on. Storing it on the
 * {@code a2a_hops} row is written elsewhere.
 */
public class A2aVerifiedDelegationAudit implements A2aVerifiedDelegationCheck.Listener {

    private static final Logger log = LoggerFactory.getLogger(A2aVerifiedDelegationAudit.class);

    /** The payload value of {@code delegation} on a hop whose chain verified. */
    public static final String VERIFIED = "verified";
    /** The payload value of {@code delegation} on a hop with an on-behalf-of bearer token, which nothing verifies. */
    public static final String UNVERIFIED = "unverified";

    /**
     * {@code delegation} on a DELEGATED hop that carries the calling runtime's verified agent-call field: the
     * person is named by the field, and no token was exchanged or passed through.
     */
    public static final String AGENT_CALL = "agent_call";

    private final A2aAuditWriter auditWriter;

    public A2aVerifiedDelegationAudit(A2aAuditWriter auditWriter) {
        this.auditWriter = Objects.requireNonNull(auditWriter, "auditWriter");
    }

    @Override
    public void verified(A2aRequest request, VerifiedDelegation verified) {
        Map<String, Object> p = hopPayload(request);
        putChain(p, verified);
        p.put("grants", grants(verified.effectiveGrants()));
        p.put("path", verified.path().stream().map(A2aVerifiedDelegationAudit::grants).toList());
        p.put("block_ids", verified.chain().blocks().stream().map(DelegationBlock::jti).toList());
        emit(A2aAuditEvents.DELEGATION_VERIFIED, request, p);

        Map<String, Object> recorded = hopPayload(request);
        recorded.put("delegation", VERIFIED);
        recorded.put("chain_digest", verified.chainDigest());
        recorded.put("depth", verified.depth());
        recorded.put("leaf_subject", verified.leafSubject());
        emit(A2aAuditEvents.DELEGATION_RECORDED, request, recorded);
    }

    @Override
    public void refused(A2aRequest request, A2aVerifiedDelegationCheck.Refusal refusal) {
        Map<String, Object> p = hopPayload(request);
        p.put("reason", refusal.reason());
        if (refusal.verified() != null) {
            putChain(p, refusal.verified());
        } else if (request.getDelegationChainHeader() != null) {
            p.put("header_fingerprint", A2aAuditEvents.fingerprint(request.getDelegationChainHeader()));
        } else {
            // A bearer token refused as unverified: named as the audit filter names it.
            p.put("delegated_token_fingerprint", A2aAuditEvents.fingerprint(request.getDelegatedToken()));
        }
        emit(A2aAuditEvents.DELEGATION_INVALID, request, p);
    }

    /**
     * The hop's verified delegation, added to one of its audit payloads: {@code verified_delegation_digest},
     * {@code _depth} and {@code _subject}. Nothing when the hop has no verified chain (none, refused, or not checked
     * yet). The names are not the gateway's own chain's {@code chain} and {@code depth}: the two chains are different
     * things. Also the verified agent-call field ({@code A2aAgentCall#putInto}).
     */
    public static void stampProvenance(Map<String, Object> payload, A2aRequest request) {
        if (request.getAgentCall() != null) {
            // The runtime's verified agent-call field: the person, the calling agent, run and runtime.
            request.getAgentCall().putInto(payload);
        }
        if (request.getRootGrant() != null) {
            payload.put("root_grant", request.getRootGrant());   // The grant a root key's new chain carried
        }
        A2aVerifiedDelegation v = request.getVerifiedDelegation();
        if (v == null) {
            return;
        }
        payload.put("verified_delegation_digest", v.chainDigest());
        payload.put("verified_delegation_depth", v.depth());
        payload.put("verified_delegation_subject", v.leafSubject());
    }

    private static void putChain(Map<String, Object> p, VerifiedDelegation v) {
        p.put("chain_digest", v.chainDigest());
        p.put("depth", v.depth());
        p.put("chain_version", v.version());   // 2 when the chain is bound to this workspace
        p.put("root_issuer", v.chain().root().iss());
        p.put("leaf_subject", v.leafSubject());
        p.put("audience", v.audience());
    }

    private static List<Map<String, String>> grants(List<DelegationGrant> grants) {
        return grants.stream().map(g -> {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("target", g.target());
            m.put("skill", g.skill());
            return m;
        }).toList();
    }

    private static Map<String, Object> hopPayload(A2aRequest request) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("source_agent_id", request.getSourceAgentId());
        p.put("target_agent_id", request.getTargetAgentId());
        p.put("skill", request.getSkill());
        p.put("operation", request.getOperation());
        p.put("principal", request.getPrincipal());
        p.put("api_key_id", request.getApiKeyId());
        p.put("auth_mode", authMode(request));
        p.put("session_id", request.getSessionId());
        p.put("trace_id", request.getTraceId());
        com.dvarahq.gateway.core.a2a.A2aTenants.stamp(p, request);   // as the doorways' events
        com.dvarahq.a2a.core.A2aProtocolVersions.stamp(p, request);
        return p;
    }

    private static String authMode(A2aRequest request) {
        A2aAgent agent = request.getResolvedAgent();
        return agent != null && agent.getAuthMode() != null ? agent.getAuthMode().name() : "STORED";
    }

    private void emit(String eventType, A2aRequest request, Map<String, Object> payload) {
        try {
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(), eventType,
                    payload));
        } catch (Exception e) {
            log.warn("Failed to write A2A audit event {} (session={}): {}", eventType, request.getSessionId(),
                    e.getMessage());
        }
    }
}
