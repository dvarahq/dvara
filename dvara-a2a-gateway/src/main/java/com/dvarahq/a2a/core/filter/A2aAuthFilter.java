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

import com.dvarahq.a2a.core.A2aCallerAuthenticator;
import com.dvarahq.a2a.core.A2aErrors;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.gateway.core.apikey.PlaneApiKeyScope;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.id.Ids;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.core.workspace.WorkspaceStatus;
import com.dvarahq.core.exception.GatewayException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * First filter in the A2A chain (order 100): authenticates the caller's DVARA API key
 * (carried on {@link A2aRequest#getPrincipal()} by the controller) and resolves the
 * workspace. Mirrors {@code McpAuthFilter}. On success sets {@code workspaceId} and replaces
 * {@code principal} with the resolved caller identity (the raw key is not propagated).
 * Auth is delegated to the shared {@link A2aCallerAuthenticator} (also used by A2A discovery);
 * this filter maps its {@code A2A_AUTH_*} exception back to an {@link A2aResponse} error
 * so the chain short-circuits cleanly.
 */
public class A2aAuthFilter implements A2aFilter {
    // Suspension enforcement . WorkspaceStatusFilter covers the LLM plane only; this
    // filter checked the API *key's* status and never loaded the workspace, so a suspended workspace with
    // a live key kept making hops. It is checked here rather than in a filter of its own because the
    // workspace id is resolved here -- and at order 100 it lands before registry (400), policy (450),
    // PII (500) and approval (600), so nothing reaches a peer agent.
    //
    // No private cache, deliberately: CachingWorkspaceRepository already carries a 60-second TTL, and
    // WorkspaceStatusFilter's extra 60-second map on top of it is why a suspend can take ~2 minutes to
    // bite on the LLM plane. Reading through leaves one cache to reason about.
    //
    // A lookup failure allows the hop, matching WorkspaceStatusFilter's miss behaviour: suspension is
    // rare and a database blip is not, so failing closed here would trade a large certain cost
    // against a small uncertain one. The deny-list channel is what fails closed.

    private static final Logger log = LoggerFactory.getLogger(A2aAuthFilter.class);

    /** The event the LLM plane's {@code WorkspaceStatusFilter} writes for a request it refuses. */
    public static final String BLOCK_EVENT = "WORKSPACE_SUSPENDED_BLOCK";

    private final A2aCallerAuthenticator authenticator;
    private final WorkspaceRepository workspaces;
    private com.dvarahq.gateway.core.a2a.A2aBusinessTasks businessTasks;

    public void setBusinessTasks(com.dvarahq.gateway.core.a2a.A2aBusinessTasks businessTasks) {
        this.businessTasks = businessTasks;
    }

    /** Where a refused hop is recorded. Null records nothing; the refusal does not depend on it. */
    private AuditWriter auditWriter;

    public void setAuditWriter(AuditWriter auditWriter) {
        this.auditWriter = auditWriter;
        authenticator.setAuditWriter(auditWriter);   // A revoked key is recorded too
        refusals.setAuditWriter(auditWriter);   // And every other refused credential
    }

    /** One {@code A2A_AUTH_REFUSED} per caller and reason a minute. Shared by every doorway this filter runs on. */
    private final com.dvarahq.a2a.core.A2aAuthRefusals refusals = new com.dvarahq.a2a.core.A2aAuthRefusals(null);

    public A2aAuthFilter(ApiKeyRepository apiKeyRepository, WorkspaceRepository workspaces) {
        this.authenticator = new A2aCallerAuthenticator(apiKeyRepository);
        this.workspaces = workspaces;
    }

    /** Service tokens as the caller. */
    public void setServiceTokens(com.dvarahq.gateway.core.auth.ServiceTokenVerifier serviceTokens) {
        authenticator.setServiceTokens(serviceTokens);
    }

    /** A user's own token from a trusted identity provider as the caller. */
    public void setUserTokens(com.dvarahq.gateway.core.auth.UserTokenVerifier userTokens) {
        authenticator.setUserTokens(userTokens);
    }

    /** The error code when a signed-in caller also sends a different delegated token. */
    public static final String DELEGATED_CONFLICT_CODE = "A2A_DELEGATED_TOKEN_CONFLICT";

    @Override
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        if (businessTasks != null && businessTasks.protects(request.getTargetAgentId())) {
            var verified = businessTasks.authorize(request);
            request.setBusinessAuthorization(null);
            request.setBusinessProof(null);
            request.setPrincipal(null);
            if (verified.isEmpty()) {
                return A2aErrors.error(403, "A2A_BUSINESS_AUTHORITY_REQUIRED", "Current business task authority is required");
            }
            var actor = verified.orElseThrow();
            var workspace = workspaces.findById(actor.workspaceId());
            if (workspace.isEmpty() || workspace.orElseThrow().getStatus() != WorkspaceStatus.ACTIVE) {
                return A2aErrors.error(403, "A2A_WORKSPACE_UNAVAILABLE", "An active workspace is required");
            }
            request.setWorkspaceId(actor.workspaceId());
            request.setPrincipal(actor.actorId());
            request.setAuthSubject(actor.actorId());
            request.setCallingAgent(actor.agentId().toString());
            request.setBusinessTaskId(actor.taskId());
            request.setBusinessStreamCurrent(actor.streamCurrent());
            if (actor.streamLeaseId() != null) {
                request.setBusinessStreamActor(actor);
            }
            request.setAttribution(com.dvarahq.gateway.core.attribution.CallerAttribution.NONE);
            MDC.put("workspace_id", actor.workspaceId());
            try {
                return chain.doFilter(request);
            } finally {
                MDC.remove("workspace_id");
            }
        }
        request.setBusinessAuthorization(null);
        request.setBusinessProof(null);
        ApiKey apiKey;
        A2aCallerAuthenticator.Caller caller;
        try {
            caller = authenticator.authenticateCaller(request.getPrincipal());
            apiKey = caller.key();
        } catch (GatewayException e) {
            log.warn("A2A auth failed ({}) for trace_id={}", e.getCode(), request.getTraceId());
            if (e instanceof A2aCallerAuthenticator.Refusal refusal) {
                recordCredentialRefusal(request, refusal);
            }
            return A2aErrors.error(401, e.getCode(), e.getMessage());
        }

        // A key with scopes may do only what its scopes name, on this plane as on the LLM one. Until
        // this check existed the planes were ungoverned by scopes -- not because the answer came back
        // empty, but because nothing asked: the LLM plane's filter is selected on the /v1 prefix and
        // never runs here. A key with no scopes at all stays unrestricted.
        //
        // Read before principal is overwritten below: the check is about the key, and the rest of
        // this method is about the request.
        if (!PlaneApiKeyScope.permits(apiKey.getScopes(), PlaneApiKeyScope.forA2aOperation(request.getOperation()))) {
            log.warn("A2A scope refusal: key id={} scopes={} operation={} trace_id={}",
                    apiKey.getId(), apiKey.getScopes(), request.getOperation(), request.getTraceId());
            recordScopeRefusal(request, caller, com.dvarahq.a2a.core.A2aAuthRefusals.INSUFFICIENT_SCOPE,
                    PlaneApiKeyScope.forA2aOperation(request.getOperation()).map(PlaneApiKeyScope::value).orElse(null));
            return A2aErrors.error(403, "A2A_SCOPE_DENIED",
                    "This API key's scopes do not cover " + request.getOperation()
                            + "; this operation needs "
                            + PlaneApiKeyScope.forA2aOperation(request.getOperation())
                                    .map(PlaneApiKeyScope::value).orElse("?") + ".");
        }

        // A service token narrowed to some agents (a2a:send:<agent>) reaches only those.
        if (caller.service() != null && request.getTargetAgentId() != null
                && !com.dvarahq.gateway.core.auth.NarrowScopes.allowsAgent(caller.service().scopes(),
                        request.getTargetAgentId())) {
            log.warn("A2A agent scope refusal: subject={} target={} trace_id={}", caller.service().subject(),
                    request.getTargetAgentId(), request.getTraceId());
            recordScopeRefusal(request, caller, com.dvarahq.a2a.core.A2aAuthRefusals.AGENT_NOT_IN_SCOPE,
                    "a2a:send:" + request.getTargetAgentId());
            return A2aErrors.error(403, "A2A_SCOPE_DENIED", "This service token's scopes name other agents; "
                    + "this hop needs a2a:send:" + request.getTargetAgentId() + ".");
        }

        if (caller.user() != null) {
            // A caller signed in at the identity provider. Its own token is what acts for it: an agent AgentRun
            // runs receives that token unchanged (A2aUpstreamOAuth), and the caller check reads the user from it. It is
            // no DVARA credential, so the passthrough rule below does not apply; a second, different token does not
            // say who acts, and is refused.
            String raw = request.getPrincipal().trim();
            String other = request.getDelegatedToken();
            if (other != null && !other.isBlank() && !other.trim().equals(raw)) {
                return A2aErrors.error(400, DELEGATED_CONFLICT_CODE, "A caller signed in with its own token must not "
                        + "send another in X-Dvara-Delegated-Authorization");
            }
            request.setDelegatedToken(raw);
            request.setCallerSignedIn(true);
        } else {
            // The key the caller authenticated with, put in X-Dvara-Delegated-Authorization, would be sent
            // to a DELEGATED peer as its bearer token. Refused here, before any agent is resolved, as MCP refuses it.
            // Any other DVARA API key or personal access token in that header is refused too.
            String passthrough = com.dvarahq.a2a.core.A2aTokenPassthrough.reason(request.getPrincipal(),
                    request.getDelegatedToken());
            if (passthrough != null) {
                com.dvarahq.a2a.core.A2aTokenPassthrough.record(auditWriter, apiKey.getWorkspaceId(), apiKey.getId(),
                        request.getTargetAgentId(), request.getOperation(), request.getTraceId(), passthrough);
                return A2aErrors.error(400, com.dvarahq.a2a.core.A2aTokenPassthrough.CODE,
                        com.dvarahq.a2a.core.A2aTokenPassthrough.message(passthrough));
            }
        }

        request.setWorkspaceId(apiKey.getWorkspaceId());
        request.setPrincipal(apiKey.getName());
        request.setApiKeyId(apiKey.getId());
        request.setKeyScopes(apiKey.getScopes());   // For the manifest's own scope rule
        if (caller.service() != null) {
            // The calling agent the token names, instead of a key bound to one agent; A3 — its scopes.
            request.setCallingAgent(caller.service().agentId());
            request.setCallerScopes(caller.service().scopes());
        }

        Workspace suspended = suspendedWorkspace(apiKey.getWorkspaceId());
        if (suspended != null) {
            log.warn("A2A hop rejected: workspace {} is SUSPENDED, trace_id={}",
                    apiKey.getWorkspaceId(), request.getTraceId());
            writeBlockEvent(request, suspended);
            return A2aErrors.error(403, "A2A_WORKSPACE_SUSPENDED", "Workspace is suspended");
        }

        MDC.put("workspace_id", apiKey.getWorkspaceId());
        try {
            return chain.doFilter(request);
        } finally {
            MDC.remove("workspace_id");
        }
    }

    /**
     * A credential refused for what it is. Platform-level: an unknown key names no workspace, and a refused
     * token's workspace claim is not trusted. Named by fingerprint, and a token's jti and client id when it has them.
     */
    private void recordCredentialRefusal(A2aRequest request, A2aCallerAuthenticator.Refusal refusal) {
        Map<String, Object> payload = basePayload(request, refusal.reason(), refusal.getCode());
        if (refusal.authMethod() != null) {
            payload.put("auth_method", refusal.authMethod());
        }
        if (refusal.fingerprint() != null) {
            payload.put("credential_fingerprint", refusal.fingerprint());
        }
        if (refusal.tokenJti() != null) {
            payload.put("token_jti", refusal.tokenJti());
        }
        if (refusal.tokenClientId() != null) {
            payload.put("client_id", refusal.tokenClientId());
        }
        String who = refusal.tokenJti() != null ? "jti:" + refusal.tokenJti() : refusal.fingerprint();
        refusals.record(null, who, payload);
    }

    /** A known caller refused for its scopes, in its workspace, by its key id. */
    private void recordScopeRefusal(A2aRequest request, A2aCallerAuthenticator.Caller caller, String reason,
                                    String requiredScope) {
        Map<String, Object> payload = basePayload(request, reason, "A2A_SCOPE_DENIED");
        ApiKey key = caller.key();
        payload.put("auth_method", caller.service() != null
                ? A2aCallerAuthenticator.SERVICE_TOKEN : A2aCallerAuthenticator.API_KEY);
        if (key.getId() != null) {
            payload.put("api_key_id", key.getId());
        }
        if (caller.service() != null && caller.service().clientId() != null) {
            payload.put("client_id", caller.service().clientId());
        }
        if (requiredScope != null) {
            payload.put("required_scope", requiredScope);
        }
        refusals.record(key.getWorkspaceId(), key.getId(), payload);
    }

    private static Map<String, Object> basePayload(A2aRequest request, String reason, String errorCode) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("reason", reason);
        payload.put("plane", "a2a");
        payload.put("error_code", errorCode);
        if (request.getOperation() != null) {
            payload.put("operation", request.getOperation());
        }
        if (request.getTargetAgentId() != null) {
            payload.put("target_agent_id", request.getTargetAgentId());
        }
        payload.put("policy_decision", "DENY");
        if (request.getTraceId() != null) {
            payload.put("trace_id", request.getTraceId());
        }
        return payload;
    }

    /** The workspace when it is suspended, or null. */
    private Workspace suspendedWorkspace(String workspaceId) {
        if (workspaceId == null || workspaceId.isBlank()) {
            return null;
        }
        try {
            return workspaces.findById(workspaceId)
                    .filter(w -> WorkspaceStatus.SUSPENDED.equals(w.getStatus()))
                    .orElse(null);
        } catch (RuntimeException e) {
            // See the class note: a lookup failure lets the hop through rather than turning a
            // database blip into an A2A outage for every workspace.
            log.warn("Could not read status for workspace {}, allowing: {}", workspaceId, e.toString());
            return null;
        }
    }

    /**
     * {@code WORKSPACE_SUSPENDED_BLOCK}, one per refused hop, in the shared audit trail where the LLM plane
     * writes it. This filter also runs on every doorway that skips the chain, so each of those is recorded
     * too. Best-effort: the 403 is the contract, the record is not allowed to break it.
     */
    private void writeBlockEvent(A2aRequest request, Workspace workspace) {
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("reason", suspendedReason(workspace));
            payload.put("plane", "a2a");
            payload.put("target_agent_id", request.getTargetAgentId());
            payload.put("operation", request.getOperation());
            payload.put("trace_id", request.getTraceId());
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(),
                    BLOCK_EVENT, payload));
        } catch (Exception e) {
            log.warn("Failed to write {} audit event: {}", BLOCK_EVENT, e.getMessage());
        }
    }

    /** The suspension reason from {@code metadata.suspendedReason}, or {@code manual}, as the LLM plane records it. */
    private static String suspendedReason(Workspace workspace) {
        Map<String, Object> metadata = workspace.getMetadata();
        if (metadata != null && metadata.get("suspendedReason") instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        return "manual";
    }

    @Override
    public int order() {
        return 100;
    }
}
