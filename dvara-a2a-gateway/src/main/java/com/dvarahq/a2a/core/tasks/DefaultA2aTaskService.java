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
package com.dvarahq.a2a.core.tasks;

import com.dvarahq.a2a.core.A2aCallerAuthenticator;
import com.dvarahq.a2a.core.A2aDoorwayControls;
import com.dvarahq.a2a.core.A2aErrors;
import com.dvarahq.a2a.core.audit.A2aAuditEvents;
import com.dvarahq.a2a.core.streaming.A2aGuardedSseIterator;
import com.dvarahq.a2a.core.streaming.A2aStreamText;
import com.dvarahq.a2a.core.streaming.A2aStreamingConnector;
import com.dvarahq.a2a.core.streaming.A2aStreamingProperties;
import com.dvarahq.a2a.core.streaming.A2aTaskStreamLedger;
import com.dvarahq.a2a.core.upstream.A2aUpstreamConnector;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aHopRecord;
import com.dvarahq.gateway.core.a2a.A2aHopRepository;
import com.dvarahq.gateway.core.a2a.A2aPolicyDecision;
import com.dvarahq.gateway.core.a2a.A2aPolicyEngine;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import com.dvarahq.gateway.core.a2a.A2aTaskService;
import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.id.Ids;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.secret.SecretProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Licensed {@link A2aTaskService}: governs the A2A task-lifecycle ops. Runs a deliberately
 * lighter chain than a message hop (the issue's scope: auth + policy + audit, workspace-scoped) — no
 * loop detection (a task op is not a delegation) and no outbound-message PII (there is no message).
 * Task <b>read</b> responses are PII-scanned; {@code tasks/resubscribe} reuses the streaming
 * guard. Forwarding reuses {@link A2aUpstreamConnector} (unary) / {@link A2aStreamingConnector}
 * (resubscribe), each keyed on {@code request.operation}.
 */
public class DefaultA2aTaskService implements A2aTaskService {

    private static final Logger log = LoggerFactory.getLogger(DefaultA2aTaskService.class);

    private final A2aCallerAuthenticator authenticator;
    private final A2aAgentRepository agentRepository;
    private final SecretProvider secretProvider;
    private final A2aPolicyEngine policyEngine;
    private final PiiEnforcer piiEnforcer;
    private final A2aAuditWriter auditWriter;
    private final A2aHopRepository hopRepository;
    private io.micrometer.core.instrument.MeterRegistry meterRegistry;
    private final A2aUpstreamConnector upstreamConnector;
    private final A2aStreamingConnector streamingConnector;
    private final A2aStreamingProperties streamingProperties;
    private final com.dvarahq.core.enforcement.StreamingEnforcementEngine streamingEngine;
    private final com.dvarahq.core.enforcement.StreamingPostureProvider postureProvider;
    private final com.dvarahq.core.audit.AuditWriter enforcementAuditWriter;
    private final com.dvarahq.core.enforcement.StreamingEnforcementTelemetry streamingTelemetry;

    public DefaultA2aTaskService(A2aCallerAuthenticator authenticator,
                                    A2aAgentRepository agentRepository,
                                    SecretProvider secretProvider,
                                    A2aPolicyEngine policyEngine,
                                    PiiEnforcer piiEnforcer,
                                    A2aAuditWriter auditWriter,
                                    A2aHopRepository hopRepository,
                                    A2aUpstreamConnector upstreamConnector,
                                    A2aStreamingConnector streamingConnector,
                                    A2aStreamingProperties streamingProperties) {
        this(authenticator, agentRepository, secretProvider, policyEngine, piiEnforcer, auditWriter,
                hopRepository, upstreamConnector, streamingConnector, streamingProperties,
                null, null, null, null);
    }

    public DefaultA2aTaskService(A2aCallerAuthenticator authenticator,
                                   A2aAgentRepository agentRepository,
                                   SecretProvider secretProvider,
                                   A2aPolicyEngine policyEngine,
                                   PiiEnforcer piiEnforcer,
                                   A2aAuditWriter auditWriter,
                                   A2aHopRepository hopRepository,
                                   A2aUpstreamConnector upstreamConnector,
                                   A2aStreamingConnector streamingConnector,
                                   A2aStreamingProperties streamingProperties,
                                   com.dvarahq.core.enforcement.StreamingEnforcementEngine streamingEngine,
                                   com.dvarahq.core.enforcement.StreamingPostureProvider postureProvider,
                                   com.dvarahq.core.audit.AuditWriter enforcementAuditWriter,
                                   com.dvarahq.core.enforcement.StreamingEnforcementTelemetry streamingTelemetry) {
        this.authenticator = authenticator;
        this.agentRepository = agentRepository;
        this.secretProvider = secretProvider;
        this.policyEngine = policyEngine;
        this.piiEnforcer = piiEnforcer;
        this.auditWriter = auditWriter;
        this.hopRepository = hopRepository;
        this.upstreamConnector = upstreamConnector;
        this.streamingConnector = streamingConnector;
        this.streamingProperties = streamingProperties;
        this.streamingEngine = streamingEngine;
        this.postureProvider = postureProvider;
        this.enforcementAuditWriter = enforcementAuditWriter;
        this.streamingTelemetry = streamingTelemetry;
    }

    private static final String PUSH_SET = "tasks/pushNotificationConfig/set";

    @Override
    public A2aResponse execute(A2aRequest request) {
        String authMode = prepare(request); // auth + resolve + policy + op audit (throws on deny)

        // SSRF-guard the workspace-supplied webhook URL before a push config reaches the peer.
        if (PUSH_SET.equals(request.getOperation())) {
            String urlError = validatePushUrl(request);
            if (urlError != null) {
                emit(A2aAuditEvents.PUSH_URL_BLOCKED, request, pushUrlPayload(request, urlError));
                A2aResponse blocked = A2aErrors.error(400, "A2A_PUSH_URL_BLOCKED",
                        "Push-notification webhook URL rejected: " + urlError);
                recordHop(request, authMode, blocked.getHttpStatus(), true, "A2A_PUSH_URL_BLOCKED", false, 0,
                        request.messageContextId());
                return blocked;
            }
            // The peer is given a gateway callback, so the notifications come through governance.
            String notGoverned = governPushConfig(request);
            if (notGoverned != null) {
                emit(A2aAuditEvents.PUSH_URL_BLOCKED, request, pushUrlPayload(request, notGoverned));
                A2aResponse refused = A2aErrors.error(503, com.dvarahq.a2a.core.push.A2aPushConfigs.NOT_AVAILABLE_CODE,
                        notGoverned);
                recordHop(request, authMode, refused.getHttpStatus(), true,
                        com.dvarahq.a2a.core.push.A2aPushConfigs.NOT_AVAILABLE_CODE, false, 0, request.messageContextId());
                return refused;
            }
        }

        A2aResponse response = upstreamConnector.filter(request, r -> null); // forward (terminal)
        if (extensions != null && response != null && response.getHttpStatus() < 400) {
            extensions.stripAnswer(request, response.getBody());   // Extension URIs not active, removed
        }
        if (pushConfigs != null && request.getOperation() != null
                && request.getOperation().startsWith("tasks/pushNotificationConfig/")
                && response != null && response.getBody() != null) {
            // The caller sees its own webhook, not the callback
            pushConfigs.restore(response.getBody(), request.getWorkspaceId(), request.getTargetAgentId());
        }
        // A task answer is held to the lifecycle: a post-terminal report, or an auth-required the
        // workspace denies, replaces the peer's answer.
        if (taskLifecycle != null) {
            response = taskLifecycle.inspect(request, response);
        }
        boolean piiInResponse = false;

        // Response-side PII on task reads — a returned task can carry message content.
        if (response != null && response.getBody() != null
                && response.getHttpStatus() >= 200 && response.getHttpStatus() < 300) {
            try {
                // Response form: a task read travels to the caller, so it is redacted irreversibly
                // or refused, never tokenized. REDACT is the correct label here for the same
                // reason — outbound enforcement is always removal, whatever the workspace configured.
                // Text parts and the strings of data parts: a returned task's data is content too.
                boolean text = A2aStreamText.rewrite(response.getBody(),
                        t -> piiEnforcer.enforceResponseBlob(t, request.getWorkspaceId()));
                if (A2aStreamText.rewriteData(response.getBody(),
                        t -> piiEnforcer.enforceResponseBlob(t, request.getWorkspaceId())) | text) {
                    piiInResponse = true;
                    response.setPiiInResponse(true);
                    emit(A2aAuditEvents.PII_DETECTED, request, piiPayload(request, "REDACT", "response"));
                }
            } catch (GatewayException e) {
                if ("PII_DETECTED".equals(e.getCode())) {
                    emit(A2aAuditEvents.PII_DETECTED, request, piiPayload(request, "BLOCK", "response"));
                    A2aResponse blocked = A2aErrors.error(400, "A2A_PII_DETECTED",
                            "Response blocked: PII detected in task result");
                    recordHop(request, authMode, blocked.getHttpStatus(), true, "A2A_PII_DETECTED", true, 0,
                            response.resultContextId() != null ? response.resultContextId() : request.messageContextId());
                    return blocked;
                }
                throw e;
            }
        }

        recordHop(request, authMode, response != null ? response.getHttpStatus() : 0,
                response != null && response.getErrorCode() != null,
                response != null ? response.getErrorCode() : null, piiInResponse,
                response != null ? response.getResponseBytes() : 0,
                response != null && response.resultContextId() != null
                        ? response.resultContextId() : request.messageContextId());
        return response;
    }

    /** Null leaves extensions undecided: nothing is sent to the peer in A2A-Extensions. */
    private com.dvarahq.a2a.core.extension.A2aExtensionGovernor extensions;

    public void setExtensions(com.dvarahq.a2a.core.extension.A2aExtensionGovernor extensions) {
        this.extensions = extensions;
    }

    /** The verifiable delegation chain check; null checks nothing. */
    private com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationCheck verifiedDelegation;

    /** Who may use the target agent; null checks nothing. */
    private com.dvarahq.a2a.core.governance.A2aCallerAccess callerAccess;

    public void setCallerAccess(com.dvarahq.a2a.core.governance.A2aCallerAccess callerAccess) {
        this.callerAccess = callerAccess;
    }

    public void setVerifiedDelegation(com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationCheck verifiedDelegation) {
        this.verifiedDelegation = verifiedDelegation;
    }

    /** The version and binding for each peer; null leaves every peer on 0.3 over JSON-RPC. */
    private com.dvarahq.a2a.core.A2aPeerProtocols peerProtocols;

    /** Routes hops to the agent runtime that takes them; null sends every hop to the agent's endpoint. */
    private com.dvarahq.a2a.core.routing.A2aRuntimeRouter router;

    public void setRouter(com.dvarahq.a2a.core.routing.A2aRuntimeRouter router) {
        this.router = router;
    }

    public void setPeerProtocols(com.dvarahq.a2a.core.A2aPeerProtocols peerProtocols) {
        this.peerProtocols = peerProtocols;
    }

    /** Kills made on any plane: checked at the start and between a stream's events. Null where none. */
    private volatile com.dvarahq.gateway.core.session.SessionKillIndex killIndex;
    private volatile com.dvarahq.gateway.core.session.SessionKillEnforcement killEnforcement;

    public void setKillIndex(com.dvarahq.gateway.core.session.SessionKillIndex killIndex,
                             com.dvarahq.gateway.core.session.SessionKillEnforcement killEnforcement) {
        this.killIndex = killIndex;
        this.killEnforcement = killEnforcement;
    }

    @Override
    public Iterator<A2aStreamEvent> resubscribe(A2aRequest request) {
        // The operator's streaming switch closes this doorway too, before authentication.
        if (!streamingProperties.isEnabled()) {
            throw new GatewayException(A2aStreamingProperties.DISABLED_CODE,
                    "Streaming is turned off on this gateway; use tasks:get");
        }
        // A resume of a task this pod has metered is a continuation, not a new hop: authorised from scratch,
        // but not counted against the hop cap again. Looked up once the caller's workspace is known, and before this
        // resume marks the task as known.
        java.util.concurrent.atomic.AtomicBoolean continues = new java.util.concurrent.atomic.AtomicBoolean();
        String authMode = prepare(request, r -> {
            continues.set(taskLedger.find(r.getWorkspaceId(), r.getTargetAgentId(), taskId(r)).isPresent());
            return continues.get();
        });
        boolean linked = continues.get();
        taskLedger.open(request.getWorkspaceId(), request.getTargetAgentId(), taskId(request));
        com.dvarahq.core.enforcement.StreamingPosture posture = postureProvider == null
                ? null : postureProvider.resolve(request.getWorkspaceId(), java.util.List.of()).piiOnly();
        // A killed session does not re-attach, and a kill while it runs ends it at the next event.
        var index = killIndex;
        if (index != null && request.getSessionId() != null
                && index.isKilled(request.getWorkspaceId(), request.getSessionId())) {
            var enforcement = killEnforcement;
            if (enforcement != null) {
                enforcement.enforced(com.dvarahq.gateway.core.session.SessionKillEnforcement.Plane.A2A,
                        request.getWorkspaceId(), request.getSessionId(),
                        index.find(request.getWorkspaceId(), request.getSessionId()).orElse(null));
            }
            throw new GatewayException(com.dvarahq.a2a.core.streaming.A2aSessionKillStreamGuard.CODE,
                    "A2A session has been killed: " + request.getSessionId());
        }
        if (request.getBusinessTaskId() != null && (request.getBusinessStreamCurrent() == null
                || !request.getBusinessStreamCurrent().getAsBoolean())) {
            throw new GatewayException("A2A_BUSINESS_AUTHORITY_REQUIRED", "Current business stream authority is required");
        }
        Iterator<A2aStreamEvent> upstream = streamingConnector.openStream(request);
        if (extensions != null) {
            upstream = extensions.guard(request, upstream);   // Extension URIs not active, removed
        }
        if (taskLifecycle != null) {
            upstream = taskLifecycle.guard(request, upstream);
        }
        upstream = com.dvarahq.a2a.core.streaming.A2aSessionKillStreamGuard.guard(upstream, index, killEnforcement,
                request.getWorkspaceId(), request.getSessionId());
        A2aGuardedSseIterator guarded = streamingEngine != null && posture != null
                ? new A2aGuardedSseIterator(upstream, streamingEngine, enforcementAuditWriter, posture,
                        streamingTelemetry, request.getWorkspaceId(),
                        streamingProperties.getMaxHeldCharacters(), streamingProperties.getMaxHeldBytes(),
                        streamingProperties.getMaxHeldEvents(),
                        outcome -> finalizeStream(request, authMode, outcome, linked))
                : new A2aGuardedSseIterator(upstream, piiEnforcer, request.getWorkspaceId(),
                        streamingProperties.getScanWindowSize(), streamingProperties.getOverlapMargin(),
                        outcome -> finalizeStream(request, authMode, outcome, linked));
        // A resume continues the task's text: what it delivers is scanned together with the end of what the
        // task streamed before, so a value split at the break is caught. The resume was authorised above, from
        // scratch, like any other call.
        return guarded.carryAcrossResume(streamCarry, request.getTargetAgentId(), taskId(request), true);
    }

    /** The end of each task's streamed text, shared with the streaming service. */
    private com.dvarahq.a2a.core.streaming.A2aStreamCarry streamCarry =
            new com.dvarahq.a2a.core.streaming.A2aStreamCarry();

    public void setStreamCarry(com.dvarahq.a2a.core.streaming.A2aStreamCarry streamCarry) {
        this.streamCarry = streamCarry;
    }

    /** The parts of each task's stream this pod has metered, shared with the streaming service. */
    private A2aTaskStreamLedger taskLedger = new A2aTaskStreamLedger();

    public void setTaskLedger(A2aTaskStreamLedger taskLedger) {
        this.taskLedger = taskLedger;
    }

    /**
     * Shared governance for every task op: auth (scopes, suspension) → resolve → policy → hop cap → op
     * audit. Throws on rejection.
     */
    private String prepare(A2aRequest request) {
        return prepare(request, r -> false);
    }

    /**
     * @param continuation asked once the workspace and agent are resolved, before the hop cap: true for a resume of
     *                     a task this pod has metered, which the cap does not count again
     */
    private String prepare(A2aRequest request, java.util.function.Predicate<A2aRequest> continuation) {
        authenticate(request);

        A2aAgent agent = resolveAgent(request);
        String authMode = agent.getAuthMode() != null ? agent.getAuthMode().name() : "STORED";

        // A peer whose Agent Card offers no interface this gateway can use: refused, recorded, not sent.
        if (agent.getPeerProtocol() != null && agent.getPeerProtocol().isRefused()) {
            String code = agent.getPeerProtocol().refusalCode();   // A2A_PEER_URL_REFUSED for a card URL
            Map<String, Object> refused = taskPayload(request, authMode);
            refused.put("error_code", code);
            emit(A2aAuditEvents.forTaskOperation(request.getOperation()), request, refused);
            recordHop(request, authMode, 502, true, code, false, 0, request.messageContextId());
            throw new GatewayException(code, com.dvarahq.a2a.core.filter.A2aPeerProtocolFilter.message(
                    request.getTargetAgentId(), agent.getPeerProtocol()));
        }
        // The hop's extensions, as the filter at 413 decides them for message:send: a peer that requires one
        // that is not active is refused, recorded, not sent.
        if (extensions != null) {
            java.util.Optional<A2aResponse> refusedExtension = extensions.negotiate(request);
            if (refusedExtension.isPresent()) {
                A2aResponse r = refusedExtension.get();
                Map<String, Object> refused = taskPayload(request, authMode);
                refused.put("error_code", r.getErrorCode());
                emit(A2aAuditEvents.forTaskOperation(request.getOperation()), request, refused);
                recordHop(request, authMode, r.getHttpStatus(), true, r.getErrorCode(), false, 0,
                        request.messageContextId());
                throw new GatewayException(r.getErrorCode(), r.getErrorMessage());
            }
        }

        // The caller's verifiable chain (DvaraDeleg), as the filter at 430 checks it for message:send. A
        // task operation invokes no skill: a grant admits it by its target and the leaf's aud (design § 4). The gateway
        // keeps no per-caller owner of a task (the task is the peer's, the agent is the workspace's), so there is no
        // owner to check beyond that.
        if (verifiedDelegation != null) {
            java.util.Optional<A2aResponse> refusedChain = verifiedDelegation.admit(request);
            if (refusedChain.isPresent()) {
                A2aResponse r = refusedChain.get();
                Map<String, Object> refused = taskPayload(request, authMode);
                refused.put("error_code", r.getErrorCode());
                emit(A2aAuditEvents.forTaskOperation(request.getOperation()), request, refused);
                recordHop(request, authMode, r.getHttpStatus(), true, r.getErrorCode(), false, 0,
                        request.messageContextId());
                // The chain's refusal reason goes to the caller in the error's data.
                throw r.getErrorDetail() != null
                        ? new GatewayException(r.getErrorCode(), r.getErrorMessage(),
                                new java.util.LinkedHashMap<>(r.getErrorDetail()))
                        : new GatewayException(r.getErrorCode(), r.getErrorMessage());
            }
        }

        // The caller must be on the agent's allowed users, as the filter at 435 checks it for message:send.
        if (callerAccess != null) {
            java.util.Optional<A2aResponse> refusedCaller = callerAccess.admit(request, agent);
            if (refusedCaller.isPresent()) {
                A2aResponse r = refusedCaller.get();
                Map<String, Object> refused = taskPayload(request, authMode);
                refused.put("error_code", r.getErrorCode());
                emit(A2aAuditEvents.forTaskOperation(request.getOperation()), request, refused);
                recordHop(request, authMode, r.getHttpStatus(), true, r.getErrorCode(), false, 0,
                        request.messageContextId());
                throw new GatewayException(r.getErrorCode(), r.getErrorMessage());
            }
        }
        // The peer credential (a token exchange among them), only for a caller who passed the check.
        resolveCredential(request, agent);

        A2aPolicyDecision decision;
        try {
            decision = policyEngine.evaluate(request);
        } catch (RuntimeException e) {
            // Fail closed, as the chain's policy filter does: a policy that cannot be compiled, or an
            // evaluation that fails, refuses the operation, audited and recorded like a denial. Uncaught it
            // reached the exception handler as a 502 with no audit event and no hop row.
            log.warn("A2A policy evaluation failed for task operation {} on {}: {}",
                    request.getOperation(), request.getTargetAgentId(), e.getMessage());
            request.setPolicyDecision("DENY");
            Map<String, Object> refused = taskPayload(request, authMode);
            refused.put("policy_decision", "DENY");
            refused.put("error_code", "A2A_POLICY_ERROR");
            emit(A2aAuditEvents.forTaskOperation(request.getOperation()), request, refused);
            recordHop(request, authMode, 403, true, "A2A_POLICY_ERROR", false, 0, request.messageContextId());
            throw new GatewayException("A2A_POLICY_ERROR", "A2A policy evaluation failed");
        }
        request.setPolicyDecision(decision.allowed() ? (decision.hasWarnings() ? "WARN" : "ALLOW") : "DENY");

        String eventType = A2aAuditEvents.forTaskOperation(request.getOperation());
        Map<String, Object> payload = taskPayload(request, authMode);
        payload.put("policy_decision", request.getPolicyDecision());
        if (!decision.allowed()) {
            payload.put("error_code", "A2A_POLICY_DENIED");
            emit(eventType, request, payload);
            recordHop(request, authMode, 403, true, "A2A_POLICY_DENIED", false, 0, request.messageContextId());
            throw new GatewayException("A2A_POLICY_DENIED",
                    decision.reason() != null ? decision.reason() : "Task op denied by A2A policy");
        }
        // The hop cap, as the chain runs it for message:send; task operations count against it
        // too. Human approval is not asked: a task operation is not a delegation, and the approval rules
        // name the skills and agents of hops.
        if (doorwayControls != null && !continuation.test(request)) {
            java.util.Optional<A2aResponse> capped = doorwayControls.enforceCap(request);
            if (capped.isPresent()) {
                A2aResponse refusal = capped.get();
                payload.put("error_code", refusal.getErrorCode());
                emit(eventType, request, payload);
                recordHop(request, authMode, refusal.getHttpStatus(), true, refusal.getErrorCode(), false, 0,
                        request.messageContextId());
                A2aDoorwayControls.refuse(refusal);
            }
        }
        emit(eventType, request, payload);
        return authMode;
    }

    private A2aAgent resolveAgent(A2aRequest request) {
        A2aAgent agent = agentRepository
                .findByAgentIdAndWorkspaceId(request.getTargetAgentId(), request.getWorkspaceId())
                .orElseThrow(() -> new GatewayException("A2A_AGENT_NOT_FOUND",
                        "A2A agent not found: " + request.getTargetAgentId()));
        if (agent.getStatus() != A2aAgentStatus.ACTIVE) {
            throw new GatewayException("A2A_AGENT_UNAVAILABLE",
                    "A2A agent is " + agent.getStatus().name().toLowerCase(Locale.ROOT) + ": " + request.getTargetAgentId());
        }
        // A runtime the gateway fronts answers message/send only; nothing is sent to it from here.
        if (com.dvarahq.a2a.core.runtime.A2aRuntimes.fronted(agent)) {
            throw new GatewayException(com.dvarahq.a2a.core.runtime.A2aRuntimes.UNSUPPORTED_CODE,
                    com.dvarahq.a2a.core.runtime.A2aRuntimes.unsupported(agent, request.getOperation()));
        }
        // An agent served by several agent runtimes: the copy pointed at the one that takes this hop.
        if (router != null) {
            var outcome = router.route(agent, request);
            if (outcome instanceof com.dvarahq.a2a.core.routing.A2aRuntimeRouter.Refused refused) {
                throw new GatewayException(refused.code(), refused.message());
            }
            agent = ((com.dvarahq.a2a.core.routing.A2aRuntimeRouter.Routed) outcome).agent();
        }
        request.setResolvedAgent(agent);
        if (peerProtocols != null) {
            agent.setPeerProtocol(peerProtocols.choose(agent));   // A refusal is acted on once audited
        }
        // A stored credential, client certificate and SigV4 signer are read before the intent (nothing leaves the
        // gateway); a token from a token endpoint only after the caller check (resolveCredential).
        if (agent.getAuthMode() != A2aAuthMode.DELEGATED && !agent.usesUpstreamOAuth()
                && agent.getCredentialRef() != null && !agent.getCredentialRef().isBlank()) {
            // Only a credential the agent's workspace owns.
            com.dvarahq.gateway.core.credential.CredentialReferences
                    .resolve(agent.getWorkspaceId(), agent.getCredentialRef(), secretProvider, ownedCredentials)
                    .ifPresent(request::setResolvedCredential);
        }
        // The client certificate a mutual-TLS peer is shown; one that is missing or unusable refuses the hop.
        var certRefused = com.dvarahq.a2a.core.upstream.A2aClientCertificates.orUnrecorded(clientCertificates)
                .apply(request);
        if (certRefused != null) {
            throw new GatewayException(certRefused.code(), certRefused.message());
        }
        // An AWS_SIGV4 peer gets every request signed; credentials that cannot be had refuse the hop.
        var sigv4Refused = com.dvarahq.a2a.core.upstream.A2aUpstreamSigV4.orUnrecorded(upstreamSigV4).apply(request);
        if (sigv4Refused != null) {
            throw new GatewayException(com.dvarahq.a2a.core.upstream.A2aUpstreamSigV4.FAILED_CODE,
                    sigv4Refused.message());
        }
        return agent;
    }

    /**
     * The token a hop gets from a token endpoint (the caller's exchanged, or an OAuth agent's), after the caller
     * check, so a caller who may not use the agent causes no call to a token endpoint.
     */
    private void resolveCredential(A2aRequest request, A2aAgent agent) {
        if (agent.getAuthMode() == A2aAuthMode.DELEGATED
                && !com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth.carriedByAgentCall(agent, request)) {
            if (request.getBusinessTaskId() != null) {
                throw new GatewayException("A2A_BUSINESS_AUTHORITY_REQUIRED", "A Gateway-owned peer credential is required");
            }
            // Exchanged, or passed through by explicit choice; a refusal sends nothing.
            var delegated = com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth.orUnwired(upstreamOAuth, secretProvider,
                    ownedCredentials).delegated(agent, request.getDelegatedToken(), request.getApiKeyId(),
                    request.getTraceId(), com.dvarahq.a2a.core.filter.A2aRegistryFilter.callingAgent(request),
                    request.isCallerSignedIn());
            if (delegated instanceof com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth.Refusal refusal) {
                throw new GatewayException(refusal.code(), refusal.message());
            }
            com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth.apply(request,
                    (com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth.Credential) delegated);
        } else if (agent.usesUpstreamOAuth()) {
            // A token from the peer's token endpoint, or no hop at all. Never a stored token instead.
            var outcome = (upstreamOAuth != null ? upstreamOAuth
                    : new com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth(null, secretProvider, ownedCredentials, null))
                    .obtain(agent, request.getTraceId());
            if (outcome instanceof com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth.Refused refused) {
                throw new GatewayException(com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth.FAILED_CODE,
                        refused.message());
            }
            request.setResolvedCredential(((com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth.Obtained) outcome).token());
        }
    }

    /**
     * Authenticates, checks the key's scopes and refuses a suspended workspace, through the
     * chain's own {@code A2aAuthFilter}. Without the doorway controls only the key is checked.
     */
    private void authenticate(A2aRequest request) {
        if (doorwayControls != null) {
            doorwayControls.authenticate(request).ifPresent(A2aDoorwayControls::refuse);
            return;
        }
        ApiKey apiKey = authenticator.authenticate(request.getPrincipal());
        String passthrough = com.dvarahq.a2a.core.A2aTokenPassthrough.reason(request.getPrincipal(),
                request.getDelegatedToken());
        if (passthrough != null) {
            com.dvarahq.a2a.core.A2aTokenPassthrough.record(null, apiKey.getWorkspaceId(), apiKey.getId(),
                    request.getTargetAgentId(), request.getOperation(), request.getTraceId(), passthrough);
            throw com.dvarahq.a2a.core.A2aTokenPassthrough.refusal(passthrough);
        }
        request.setWorkspaceId(apiKey.getWorkspaceId());
        request.setPrincipal(apiKey.getName());
        request.setApiKeyId(apiKey.getId());
    }

    /** The task lifecycle; null where none is wired. */
    private A2aTaskLifecycle taskLifecycle;

    public void setTaskLifecycle(A2aTaskLifecycle taskLifecycle) {
        this.taskLifecycle = taskLifecycle;
    }

    /** The chain's auth, cap and approval steps. */
    private com.dvarahq.a2a.core.A2aDoorwayControls doorwayControls;

    public void setDoorwayControls(com.dvarahq.a2a.core.A2aDoorwayControls doorwayControls) {
        this.doorwayControls = doorwayControls;
    }

    /** Null resolves nothing for a workspace-owned agent. */
    private com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver ownedCredentials;

    /** Reads and checks mutual-TLS agents' client certificates; null checks them without recording. */
    private com.dvarahq.a2a.core.upstream.A2aClientCertificates clientCertificates;

    public void setClientCertificates(com.dvarahq.a2a.core.upstream.A2aClientCertificates clientCertificates) {
        this.clientCertificates = clientCertificates;
    }

    /** Signs hops to AWS_SIGV4 agents. Null signs with stored credentials only and records nothing. */
    private com.dvarahq.a2a.core.upstream.A2aUpstreamSigV4 upstreamSigV4;

    public void setUpstreamSigV4(com.dvarahq.a2a.core.upstream.A2aUpstreamSigV4 upstreamSigV4) {
        this.upstreamSigV4 = upstreamSigV4;
    }

    /** Obtains OAuth tokens for agents that use client credentials. Null refuses those agents' hops. */
    private com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth upstreamOAuth;

    public void setUpstreamOAuth(com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth upstreamOAuth) {
        this.upstreamOAuth = upstreamOAuth;
    }

    public void setOwnedCredentials(com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver ownedCredentials) {
        this.ownedCredentials = ownedCredentials;
    }

    private void finalizeStream(A2aRequest request, String authMode, A2aGuardedSseIterator.Outcome outcome,
                                boolean linked) {
        try {
            boolean tooLarge = com.dvarahq.a2a.core.upstream.A2aUpstreamConnector.RESPONSE_TOO_LARGE.equals(outcome.errorCode());
            if (tooLarge) {
                // The gateway cut the peer's stream at its limit: the gateway's decision, recorded as a DENY.
                request.setPolicyDecision("DENY");
            }
            Map<String, Object> p = taskPayload(request, authMode);
            p.put("policy_decision", request.getPolicyDecision());
            p.put("event_count", outcome.eventCount());
            // pii_enforced_group_count: continuation groups that held at least one PII detection.
            // pii_entity_count: the detections themselves. Both are emitted — the historical key
            // once counted groups and then controls and is frozen by ADR §9; it now measures
            // what its name says.
            p.put("pii_enforced_group_count", outcome.enforcedGroupCount());
            p.put("pii_entity_count", outcome.piiEntityCount());
            if (outcome.scanIncomplete()) {
                // Immediate delivery exceeded the retained prefix. The prefix was scanned once;
                // the delivered tail could not be scanned and is reported explicitly.
                p.put("scan_incomplete", true);
            }
            if (outcome.scanFailed()) {
                p.put("scan_failed", true);
            }
            if (outcome.truncated()) {
                p.put("truncated", true);
            }
            p.put("blocked", outcome.blocked());
            if (outcome.errorCode() != null) {
                p.put("error_code", outcome.errorCode());
            }
            // This part of the task, and the task so far. The earlier summaries stay as written; this one
            // names them and carries the totals, so the task's last summary covers all of it.
            String summaryId = Ids.newId();
            A2aTaskStreamLedger.Totals before = taskLedger.find(request.getWorkspaceId(), request.getTargetAgentId(),
                    taskId(request)).orElse(null);
            A2aTaskStreamLedger.Totals totals = taskLedger.record(request.getWorkspaceId(),
                    request.getTargetAgentId(), taskId(request), new A2aTaskStreamLedger.Part(summaryId,
                            outcome.eventCount(), outcome.responseBytes(), outcome.piiEntityCount(),
                            outcome.enforcedGroupCount(), outcome.blocked()));
            p.put("continuation", linked ? "linked" : "unknown");
            if (linked && before != null) {
                p.put("continues_summaries", before.summaryEventIds());
            }
            p.put("task_part", totals.parts());
            Map<String, Object> taskTotals = new LinkedHashMap<>();
            taskTotals.put("parts", totals.parts());
            taskTotals.put("event_count", totals.eventCount());
            taskTotals.put("response_bytes", totals.responseBytes());
            taskTotals.put("pii_entity_count", totals.piiEntityCount());
            taskTotals.put("pii_enforced_group_count", totals.piiEnforcedGroupCount());
            taskTotals.put("blocked", totals.blocked());
            p.put("task_totals", taskTotals);
            emit(summaryId, A2aAuditEvents.STREAM_SUMMARY, request, p);
            recordHop(request, authMode, outcome.blocked() ? 400 : tooLarge ? 502 : 200,
                    outcome.blocked() || outcome.errorCode() != null,
                    outcome.errorCode(), outcome.enforcedGroupCount() > 0,
                    outcome.responseBytes(),   // The bytes read, not the event count
                    request.messageContextId());
        } catch (com.dvarahq.gateway.core.localstore.RecordNotKeptException e) {
            throw e;   // The stream does not end cleanly without its hop row
        } catch (Exception e) {
            log.warn("Failed to finalize A2A task resubscribe (session={}): {}",
                    request.getSessionId(), e.getMessage());
        }
    }

    private Map<String, Object> taskPayload(A2aRequest request, String authMode) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("target_agent_id", request.getTargetAgentId());
        p.put("operation", request.getOperation());
        p.put("task_id", taskId(request));
        p.put("principal", request.getPrincipal());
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

    private static String taskId(A2aRequest request) {
        return request.getParams() != null && request.getParams().get("id") instanceof String id ? id : null;
    }

    /** @return an error message if the push-config webhook URL is missing / SSRF-blocked / not https, else null. */
    private String validatePushUrl(A2aRequest request) {
        Map<String, Object> params = request.getParams();
        if (params == null || !(params.get("pushNotificationConfig") instanceof Map<?, ?> cfg)) {
            return "pushNotificationConfig is required";
        }
        Object url = ((Map<?, ?>) cfg).get("url");
        String value = url instanceof String s ? s : null;
        String blocked = com.dvarahq.gateway.core.net.EgressUrlValidator.reject(value);
        // The peer posts the task's result to this URL; over http:// it crosses the network in clear text.
        return blocked != null ? blocked : transport.rejectCallback(value);
    }

    /**
     * Replaces the workspace's webhook in the push config with a gateway callback, unless the workspace chose
     * direct delivery. Returns why the config cannot be governed, or null.
     */
    @SuppressWarnings("unchecked")
    private String governPushConfig(A2aRequest request) {
        if (pushConfigs == null) {
            return null;
        }
        Map<String, Object> params = new LinkedHashMap<>(request.getParams());
        Map<String, Object> cfg = new LinkedHashMap<>((Map<String, Object>) params.get("pushNotificationConfig"));
        Object task = params.get("taskId") != null ? params.get("taskId") : params.get("id");
        var prepared = pushConfigs.prepare(request.getWorkspaceId(), request.getTargetAgentId(),
                task == null ? null : task.toString(), cfg,
                com.dvarahq.a2a.core.wire.A2aWire.callerVersion(request),
                com.dvarahq.a2a.core.wire.A2aWire.peerVersion(request));
        if (prepared.refused()) {
            return prepared.refusal();
        }
        params.put("pushNotificationConfig", cfg);
        request.setParams(params);
        return null;
    }

    /** Null where no push governance is wired (a hand-built service). */
    private com.dvarahq.a2a.core.push.A2aPushConfigs pushConfigs;

    public void setPushConfigs(com.dvarahq.a2a.core.push.A2aPushConfigs pushConfigs) {
        this.pushConfigs = pushConfigs;
    }

    /** Whether a push callback may be http://. Unset means https:// only. */
    public void setTransport(com.dvarahq.gateway.core.a2a.A2aEndpointTransport transport) {
        this.transport = transport == null ? com.dvarahq.gateway.core.a2a.A2aEndpointTransport.httpsOnly()
                : transport;
    }

    private com.dvarahq.gateway.core.a2a.A2aEndpointTransport transport =
            com.dvarahq.gateway.core.a2a.A2aEndpointTransport.httpsOnly();

    private Map<String, Object> pushUrlPayload(A2aRequest request, String reason) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("target_agent_id", request.getTargetAgentId());
        p.put("operation", request.getOperation());
        p.put("task_id", taskId(request));
        p.put("reason", reason);
        p.put("session_id", request.getSessionId());
        p.put("trace_id", request.getTraceId());
        com.dvarahq.gateway.core.attribution.CallerAttribution.putOnAudit(p, request.getAttribution(), request.getSessionId());
        return p;
    }

    private Map<String, Object> piiPayload(A2aRequest request, String action, String side) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("action", action);
        p.put("side", side);
        p.put("target_agent_id", request.getTargetAgentId());
        p.put("operation", request.getOperation());
        p.put("session_id", request.getSessionId());
        p.put("trace_id", request.getTraceId());
        com.dvarahq.gateway.core.attribution.CallerAttribution.putOnAudit(p, request.getAttribution(), request.getSessionId());
        return p;
    }

    private void recordHop(A2aRequest request, String authMode, int httpStatus, boolean error,
                           String errorCode, boolean piiInResponse, long responseBytes, String contextId) {
        try {
            A2aHopRecord hop = A2aHopRecord.builder()
                    .id(Ids.newId())
                    .workspaceId(request.getWorkspaceId())
                    .tags(request.recordedTags())
                    .sessionId(request.getSessionId())
                    .contextId(contextId)
                    .traceId(request.getTraceId())
                    .sourceAgentId(request.getSourceAgentId())
                    .targetAgentId(request.getTargetAgentId())
                    .operation(request.getOperation())
                    .principal(request.getPrincipal())
                    .apiKeyId(request.getApiKeyId())
                    .authMode(authMode)
                    .authScheme(com.dvarahq.gateway.core.a2a.A2aSecuritySchemes.schemeUsed(request))
                    .credentialFingerprint(
                            com.dvarahq.gateway.core.a2a.A2aSecuritySchemes.storedCredentialFingerprint(request))
                    .policyDecision(request.getPolicyDecision())
                    .httpStatus(httpStatus)
                    .latencyMs(0)
                    .responseBytes(responseBytes)
                    .error(error)
                    .errorCode(errorCode)
                    .piiInResponse(piiInResponse)
                    .requestedTenant(com.dvarahq.gateway.core.a2a.A2aTenants.requested(request))
                    .peerTenant(com.dvarahq.gateway.core.a2a.A2aTenants.outbound(request.getResolvedAgent()))
                    .peerA2aVersion(com.dvarahq.a2a.core.A2aProtocolVersions.recordedPeerVersion(request.getResolvedAgent()))
                    .peerA2aBinding(com.dvarahq.a2a.core.A2aProtocolVersions.recordedPeerBinding(request.getResolvedAgent()))
                    .refusedBeforePeer(!request.isPeerReached())   // A hop refused before its peer is not counted
                    .timestamp(Instant.now())
                    .verifiedDelegation(request.getVerifiedDelegation())   // Null unless the chain verified
                    .build();
            com.dvarahq.a2a.core.A2aHopMetrics.hop(meterRegistry, hop);   // Q3-03-8
            com.dvarahq.a2a.core.upstream.A2aDelegationRecord.stamp(hop, request);
            hopRepository.save(hop);
        } catch (com.dvarahq.gateway.core.localstore.RecordNotKeptException e) {
            // The hop's row is on disk before the hop is answered, or the hop is answered with an error.
            throw e;
        } catch (Exception e) {
            log.warn("Failed to record A2A task hop row (op={} session={}): {}",
                    request.getOperation(), request.getSessionId(), e.getMessage());
        }
    }

    private void emit(String eventType, A2aRequest request, Map<String, Object> payload) {
        emit(Ids.newId(), eventType, request, payload);
    }

    private void emit(String eventId, String eventType, A2aRequest request, Map<String, Object> payload) {
        if (eventType == null) {
            return;
        }
        try {
            auditWriter.write(new AuditEvent(eventId, Instant.now(),
                    request.getWorkspaceId(), eventType, payload));
        } catch (Exception e) {
            log.warn("Failed to write A2A audit event {} (session={}): {}",
                    eventType, request.getSessionId(), e.getMessage());
        }
    }

    /** Optional; without one the hop is still logged, only not counted. */
    public void setMeterRegistry(io.micrometer.core.instrument.MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }
}
