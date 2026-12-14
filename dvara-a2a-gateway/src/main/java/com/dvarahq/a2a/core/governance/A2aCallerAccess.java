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
package com.dvarahq.a2a.core.governance;

import com.dvarahq.gateway.core.auth.NarrowScopes;

import com.dvarahq.a2a.core.A2aErrors;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aDelegationChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.auth.UserTokenAudiences;
import com.dvarahq.gateway.core.auth.UserTokenVerifier;
import com.dvarahq.gateway.core.registry.AllowedCallers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Who may use the target agent, on every A2A doorway: message send (the chain's filter at 435),
 * stream and task operations (their services call {@link #admit}).
 *
 * <p>First the user: the hop's {@code X-Dvara-Delegated-Authorization} bearer token, checked by the
 * {@link UserTokenVerifier}, gives {@code auth.sub}, the email and {@code auth.groups} for the allowed users check and
 * for A2A policy. A token that is missing or does not verify gives no user, which is no refusal by itself. Then, when
 * the agent has a non-empty allowed users list, the caller must match one list (user, groups, calling agent, API key)
 * or the hop is refused with 403 {@value #CODE} and the event of the same name. An empty list changes nothing.
 */
public class A2aCallerAccess {

    private static final Logger log = LoggerFactory.getLogger(A2aCallerAccess.class);

    /** The error code and audit event of a refused caller. */
    public static final String CODE = "A2A_CALLER_NOT_ALLOWED";

    private final UserTokenVerifier verifier;
    private final A2aAuditWriter auditWriter;

    /**
     * @param verifier    null verifies no user token
     * @param auditWriter null records nothing; the refusal does not depend on it
     */
    public A2aCallerAccess(UserTokenVerifier verifier, A2aAuditWriter auditWriter) {
        this.verifier = verifier;
        this.auditWriter = auditWriter;
    }

    /** The agent-call field's check. Null refuses every field, since nothing can verify it. */
    private A2aAgentCalls agentCalls;

    public void setAgentCalls(A2aAgentCalls agentCalls) {
        this.agentCalls = agentCalls;
    }

    /**
     * Stamps the verified user on {@code request}. A user token for another workspace is refused at once; one
     * issued for another app gives no user, and is refused only where the user is needed (an agent whose allowed
     * users list names users or groups), because a passed-through token may rightly be meant for the peer.
     *
     * @return the refusal, or empty
     */
    private Optional<A2aResponse> identify(A2aRequest request, A2aAgent agent) {
        if (request.getAuthSubject() != null || verifier == null) {
            return Optional.empty();
        }
        String token = request.getDelegatedToken();
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        UserTokenVerifier.Outcome outcome = verifier.check(token);
        if (outcome instanceof UserTokenVerifier.Verified v) {
            UserTokenVerifier.VerifiedUser user = v.user();
            if (!user.fitsWorkspace(request.getWorkspaceId())) {
                return Optional.of(refuse(request, agent, UserTokenAudiences.WRONG_WORKSPACE, 403,
                        "The user token names another workspace than the caller's", user.issuer()));
            }
            // A token on the user's behalf narrowed to some agents (a2a:send:<agent>) reaches only those.
            String target = agent != null ? agent.getAgentId() : request.getTargetAgentId();
            if (target != null && !NarrowScopes.allowsAgent(user.scopes(), target)) {
                return Optional.of(scopeRefusal(request, target));
            }
            request.setAuthSubject(user.subject());
            request.setAuthEmail(user.email());
            request.setAuthGroups(user.groups().isEmpty() ? null : user.groups());
            request.setAuthIssuer(user.issuer());
        } else if (outcome instanceof UserTokenVerifier.WrongAudience wrong && agent != null
                && AllowedCallers.restricts(agent.getAllowedUsers())
                && (!agent.getAllowedUsers().users().isEmpty() || !agent.getAllowedUsers().groups().isEmpty())) {
            return Optional.of(refuse(request, agent, UserTokenAudiences.WRONG_AUDIENCE, 401, wrong.reason(),
                    wrong.issuer()));
        }
        return Optional.empty();
    }

    /** Stamps the verified user for policy, with no allowed users check. */
    public void identify(A2aRequest request) {
        identify(request, null);
    }

    /** The 403 of a hop to an agent the credential's narrow {@code a2a:send:<agent>} scopes leave out. */
    private static A2aResponse scopeRefusal(A2aRequest request, String target) {
        log.info("A2A agent scope refusal: target={} workspace={} trace_id={}", target, request.getWorkspaceId(),
                request.getTraceId());
        return A2aErrors.error(403, "A2A_SCOPE_DENIED", "This call's token scopes name other agents; this hop "
                + "needs a2a:send:" + target + ".");
    }

    /** The 403 for a caller on none of {@code agent}'s lists, or a refused user token, or empty. */
    public Optional<A2aResponse> admit(A2aRequest request, A2aAgent agent) {
        if (agentCalls != null) {
            // A runtime's signed agent-call field names the person and the calling agent; checked first.
            Optional<A2aResponse> fieldRefused = agentCalls.admit(request);
            if (fieldRefused.isPresent()) {
                return fieldRefused;
            }
        } else if (request.getAgentCallHeader() != null && request.getAgentCall() == null) {
            return Optional.of(new A2aAgentCalls(null, auditWriter, null).admit(request).orElseThrow());
        }
        String target = agent != null ? agent.getAgentId() : request.getTargetAgentId();
        if (target != null && request.getCallerScopes() != null
                && !NarrowScopes.allowsAgent(request.getCallerScopes(), target)) {
            return Optional.of(scopeRefusal(request, target));
        }
        Optional<A2aResponse> tokenRefused = identify(request, agent);
        if (tokenRefused.isPresent()) {
            return tokenRefused;
        }
        if (agent == null || !AllowedCallers.restricts(agent.getAllowedUsers())) {
            return Optional.empty();
        }
        AllowedCallers.Caller caller = caller(request);
        String admittedBy = AllowedCallers.admittedBy(agent.getAllowedUsers(), caller);
        if (admittedBy != null && request.getAgentCall() != null && "agents".equals(admittedBy)) {
            // An agent call admitted by the calling agent alone: the bundle must map that agent to the runtime
            // that signed the field. Otherwise only the person, the groups or the key may admit it.
            boolean mapped = agentCalls != null && agentCalls.agentMapsToSigner(request);
            if (!mapped) {
                AllowedCallers.Caller withoutAgent = new AllowedCallers.Caller(caller.userId(), caller.email(),
                        caller.groups(), null, caller.apiKeyId());
                if (AllowedCallers.admittedBy(agent.getAllowedUsers(), withoutAgent) != null) {
                    return recordedCallerRefusal(request, agent);
                }
                return Optional.of((agentCalls != null ? agentCalls : new A2aAgentCalls(null, auditWriter, null))
                        .refuseUnmappedAgent(request, agent.getAgentId()));
            }
        }
        if (admittedBy != null) {
            return recordedCallerRefusal(request, agent);
        }
        log.info("A2A caller not allowed: agentId={} workspace={} trace_id={}", agent.getAgentId(),
                request.getWorkspaceId(), request.getTraceId());
        record(request, agent, caller);
        return Optional.of(A2aErrors.error(403, CODE, "The caller is not on the allowed users of A2A agent '"
                + agent.getAgentId() + "'"));
    }

    /** The code of a hop the run's recorded caller may not make, though the agent acting for them may. */
    public static final String CALLER_CODE = "A2A_RECORDED_CALLER_NOT_ALLOWED";

    /**
     * The run's caller, as the gateway recorded them in the signed chain it arrived with, when the hop is
     * not made by that person's own verified token: an agent acting for them with its own token. Null when the chain
     * records nobody (a run with no caller: the agent's rights alone apply), or when the verified caller is that
     * person. Only a chain the hop's key is bound to counts (the agent_binding check), so a chain passed on to an
     * unbound key never stands for its caller.
     */
    static AllowedCallers.Caller recordedCaller(A2aRequest request) {
        A2aDelegationChain chain = request.getDelegation();
        if (chain == null || chain.caller() == null || request.getBoundAgentId() == null) {
            return null;
        }
        A2aDelegationChain.Caller recorded = chain.caller();
        if (recorded.subject().equals(request.getAuthSubject())
                && java.util.Objects.equals(recorded.issuer(), request.getAuthIssuer())) {
            return null;
        }
        return new AllowedCallers.Caller(recorded.subject(), null, recorded.groups(), null, null);
    }

    /**
     * BR-001 — the recorded caller only narrows: a hop the agent may make is refused when the target's allowed
     * users would not admit the person it acts for. Nothing changes for a target with no allowed users.
     */
    private Optional<A2aResponse> recordedCallerRefusal(A2aRequest request, A2aAgent agent) {
        if (agent == null || !AllowedCallers.restricts(agent.getAllowedUsers())) {
            return Optional.empty();
        }
        AllowedCallers.Caller recorded = recordedCaller(request);
        if (recorded == null || AllowedCallers.admittedBy(agent.getAllowedUsers(), recorded) != null) {
            return Optional.empty();
        }
        log.info("A2A hop refused for its recorded caller: agentId={} workspace={} trace_id={}", agent.getAgentId(),
                request.getWorkspaceId(), request.getTraceId());
        if (auditWriter != null) {
            try {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("target_agent_id", agent.getAgentId());
                p.put("operation", request.getOperation());
                p.put("api_key_id", request.getApiKeyId());
                p.put("acting_agent_id", request.getBoundAgentId());
                p.put("on_behalf_of", recorded.userId());
                p.put("on_behalf_of_issuer", request.getDelegation().caller().issuer());
                p.put("caller_groups", recorded.groups().size());
                p.put("allowed_users", agent.getAllowedUsers().summary());
                p.put("policy_decision", "DENY");
                p.put("error_code", CALLER_CODE);
                p.put("trace_id", request.getTraceId());
                p.values().removeIf(java.util.Objects::isNull);
                auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(), CALLER_CODE,
                        p));
            } catch (Exception e) {
                log.warn("Failed to write {}: {}", CALLER_CODE, e.getMessage());
            }
        }
        return Optional.of(A2aErrors.error(403, CALLER_CODE, "The person this run acts for is not on the allowed "
                + "users of A2A agent '" + agent.getAgentId() + "'"));
    }

    /** A refused user token: the error, and the event of the same name. Never the token. */
    private A2aResponse refuse(A2aRequest request, A2aAgent agent, String code, int status, String reason,
                               String issuer) {
        log.info("A2A user token refused: code={} target={} workspace={} trace_id={}", code,
                request.getTargetAgentId(), request.getWorkspaceId(), request.getTraceId());
        if (auditWriter != null) {
            try {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("plane", "a2a");
                p.put("target_agent_id", agent != null ? agent.getAgentId() : request.getTargetAgentId());
                p.put("operation", request.getOperation());
                p.put("api_key_id", request.getApiKeyId());
                p.put("token_issuer", issuer);
                p.put("reason", reason);
                p.put("policy_decision", "DENY");
                p.put("error_code", code);
                p.put("trace_id", request.getTraceId());
                p.values().removeIf(java.util.Objects::isNull);
                auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(), code, p));
            } catch (Exception e) {
                log.warn("Failed to write {}: {}", code, e.getMessage());
            }
        }
        return A2aErrors.error(status, code, code.equals(UserTokenAudiences.WRONG_WORKSPACE) ? reason
                : "The user token was not issued for this gateway: " + reason);
    }

    /** Who is calling, as far as the gateway verified it. */
    public static AllowedCallers.Caller caller(A2aRequest request) {
        String agent = request.getSourceAgentId() != null ? request.getSourceAgentId()
                : request.getBoundAgentId() != null ? request.getBoundAgentId() : request.getCallingAgent();
        return new AllowedCallers.Caller(request.getAuthSubject(), request.getAuthEmail(), request.getAuthGroups(),
                agent, request.getApiKeyId());
    }

    private void record(A2aRequest request, A2aAgent agent, AllowedCallers.Caller caller) {
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("target_agent_id", agent.getAgentId());
            p.put("operation", request.getOperation());
            p.put("api_key_id", caller.apiKeyId());
            p.put("source_agent_id", caller.agentId());
            p.put("auth_sub", caller.userId());
            p.put("auth_issuer", request.getAuthIssuer());
            p.put("user_token_verified", caller.userId() != null);
            p.put("caller_groups", caller.groups().size());
            p.put("allowed_users", agent.getAllowedUsers().summary());
            p.put("policy_decision", "DENY");
            p.put("error_code", CODE);
            p.put("trace_id", request.getTraceId());
            p.values().removeIf(java.util.Objects::isNull);
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(), CODE, p));
        } catch (Exception e) {
            log.warn("Failed to write {}: {}", CODE, e.getMessage());
        }
    }
}
