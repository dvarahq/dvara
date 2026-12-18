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
package com.dvarahq.a2a.core.streaming;

import com.dvarahq.a2a.core.A2aCallerAuthenticator;
import com.dvarahq.a2a.core.A2aDoorwayControls;
import com.dvarahq.a2a.core.audit.A2aAuditEvents;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aHopRecord;
import com.dvarahq.gateway.core.a2a.A2aHopRepository;
import com.dvarahq.gateway.core.a2a.A2aLoopDetectionResult;
import com.dvarahq.gateway.core.a2a.A2aLoopDetector;
import com.dvarahq.gateway.core.a2a.A2aPolicyDecision;
import com.dvarahq.gateway.core.a2a.A2aPolicyEngine;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aSessionTracker;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import com.dvarahq.gateway.core.a2a.A2aStreamingService;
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
 * Licensed {@link A2aStreamingService}: governs an A2A {@code message/stream} hop by running
 * the same pre-stream governance as the unary chain — but by calling the engines directly, the way
 * {@code DefaultA2aDiscoveryService} does (the unary filter chain returns one {@link A2aResponse},
 * which doesn't fit a stream).
 *
 * <p>authenticate (scopes, suspension) → resolve agent → {@code A2A_HOP_INTENT} → policy → PII
 * (outbound message) → loop → session kill-switch → hop cap → human approval → open the peer stream → wrap in {@link A2aGuardedSseIterator} → write the
 * {@code A2A_STREAM_SUMMARY} + {@code a2a_hops} row when the stream ends. A rejection throws
 * {@code GatewayException} (the controller emits a single error event) after recording
 * {@code A2A_HOP_DENIED}.</p>
 */
public class DefaultA2aStreamingService implements A2aStreamingService {

    private static final Logger log = LoggerFactory.getLogger(DefaultA2aStreamingService.class);

    private final A2aCallerAuthenticator authenticator;
    private final A2aAgentRepository agentRepository;
    private final SecretProvider secretProvider;
    private final A2aPolicyEngine policyEngine;
    private final PiiEnforcer piiEnforcer;
    /** {@code a2a.limits.max-message-length}; {@code 0} or less is no limit. */
    private volatile int maxMessageLength = 50_000;
    private final A2aLoopDetector loopDetector;
    private final A2aSessionTracker sessionTracker;
    private final A2aAuditWriter auditWriter;
    private final A2aHopRepository hopRepository;
    private io.micrometer.core.instrument.MeterRegistry meterRegistry;
    private final A2aStreamingConnector connector;
    private final A2aStreamingProperties properties;
    private final com.dvarahq.core.enforcement.StreamingEnforcementEngine streamingEngine;
    private final com.dvarahq.core.enforcement.StreamingPostureProvider postureProvider;
    private final com.dvarahq.core.audit.AuditWriter enforcementAuditWriter;
    private final com.dvarahq.core.enforcement.StreamingEnforcementTelemetry streamingTelemetry;

    public DefaultA2aStreamingService(A2aCallerAuthenticator authenticator,
                                         A2aAgentRepository agentRepository,
                                         SecretProvider secretProvider,
                                         A2aPolicyEngine policyEngine,
                                         PiiEnforcer piiEnforcer,
                                         A2aLoopDetector loopDetector,
                                         A2aSessionTracker sessionTracker,
                                         A2aAuditWriter auditWriter,
                                         A2aHopRepository hopRepository,
                                         A2aStreamingConnector connector,
                                         A2aStreamingProperties properties) {
        this(authenticator, agentRepository, secretProvider, policyEngine, piiEnforcer, loopDetector,
                sessionTracker, auditWriter, hopRepository, connector, properties,
                null, null, null, null);
    }

    public DefaultA2aStreamingService(A2aCallerAuthenticator authenticator,
                                        A2aAgentRepository agentRepository,
                                        SecretProvider secretProvider,
                                        A2aPolicyEngine policyEngine,
                                        PiiEnforcer piiEnforcer,
                                        A2aLoopDetector loopDetector,
                                        A2aSessionTracker sessionTracker,
                                        A2aAuditWriter auditWriter,
                                        A2aHopRepository hopRepository,
                                        A2aStreamingConnector connector,
                                        A2aStreamingProperties properties,
                                        com.dvarahq.core.enforcement.StreamingEnforcementEngine streamingEngine,
                                        com.dvarahq.core.enforcement.StreamingPostureProvider postureProvider,
                                        com.dvarahq.core.audit.AuditWriter enforcementAuditWriter,
                                        com.dvarahq.core.enforcement.StreamingEnforcementTelemetry streamingTelemetry) {
        this.authenticator = authenticator;
        this.agentRepository = agentRepository;
        this.secretProvider = secretProvider;
        this.policyEngine = policyEngine;
        this.piiEnforcer = piiEnforcer;
        this.loopDetector = loopDetector;
        this.sessionTracker = sessionTracker;
        this.auditWriter = auditWriter;
        this.hopRepository = hopRepository;
        this.connector = connector;
        this.properties = properties;
        this.streamingEngine = streamingEngine;
        this.postureProvider = postureProvider;
        this.enforcementAuditWriter = enforcementAuditWriter;
        this.streamingTelemetry = streamingTelemetry;
    }

    @Override
    public Iterator<A2aStreamEvent> openStream(A2aRequest request) {
        // Stream hop rows recorded a latency of 0. A stream's latency is open to last event.
        long startedAt = System.currentTimeMillis();
        // 0. The operator's switch, before anything else: a closed doorway authenticates nobody
        //    and calls no peer.
        if (!properties.isEnabled()) {
            throw new GatewayException(A2aStreamingProperties.DISABLED_CODE,
                    "Streaming is turned off on this gateway; use message:send");
        }
        // 1. Authenticate, check the key's scopes, refuse a suspended workspace (throws A2A_* — the
        //    controller emits an error event).
        authenticate(request);

        // 2. Resolve the target agent (pre-intent; unresolved = not a governed hop). Its credential is resolved after
        //    the caller check.
        A2aAgent agent = resolveAgent(request);
        String authMode = agent.getAuthMode() != null ? agent.getAuthMode().name() : "STORED";

        // 3. Intent — the hop is a real, resolved delegation from here on.
        emit(A2aAuditEvents.HOP_INTENT, request, intentPayload(request, authMode));

        // A peer whose Agent Card offers no interface this gateway can use: refused, recorded, not sent.
        if (agent.getPeerProtocol() != null && agent.getPeerProtocol().isRefused()) {
            denyAndThrow(request, startedAt, authMode, agent.getPeerProtocol().refusalCode(),   // Or the URL refusal
                    com.dvarahq.a2a.core.filter.A2aPeerProtocolFilter.message(request.getTargetAgentId(),
                            agent.getPeerProtocol()));
        }
        // The hop's extensions, as the filter at 413 decides them for message:send.
        if (extensions != null) {
            java.util.Optional<com.dvarahq.gateway.core.a2a.A2aResponse> refused = extensions.negotiate(request);
            if (refused.isPresent()) {
                denyAndThrow(request, startedAt, authMode, refused.get().getErrorCode(), refused.get().getErrorMessage());
            }
        }

        // 3a. The delegation chain the hop arrived with, as the chain filter at 415 checks it for
        //     message:send: a chain that is present but does not verify fails closed.
        if (delegation != null) {
            java.util.Optional<com.dvarahq.gateway.core.a2a.A2aResponse> refused = delegation.admit(request);
            if (refused.isPresent()) {
                denyAndThrow(request, startedAt, authMode, refused.get().getErrorCode(), refused.get().getErrorMessage());
            }
        }

        // 3a'. The caller's verifiable chain (DvaraDeleg), as the filter at 430 checks it for message:send:
        //     verified, the hop admitted by its grants and the grants stamped, before policy can see the hop.
        if (verifiedDelegation != null) {
            java.util.Optional<com.dvarahq.gateway.core.a2a.A2aResponse> refused = verifiedDelegation.admit(request);
            if (refused.isPresent()) {
                denyAndThrow(request, startedAt, authMode, refused.get().getErrorCode(), refused.get().getErrorMessage(),
                        refused.get().getErrorDetail());
            }
        }

        // 3a''. The caller must be on the agent's allowed users, as the filter at 435 checks it for message:send.
        if (callerAccess != null) {
            java.util.Optional<com.dvarahq.gateway.core.a2a.A2aResponse> refused = callerAccess.admit(request, agent);
            if (refused.isPresent()) {
                denyAndThrow(request, startedAt, authMode, refused.get().getErrorCode(), refused.get().getErrorMessage());
            }
        }
        // 3a-credential. The peer credential (a token exchange among them), only for a caller who passed.
        try {
            resolveCredential(request, agent);
        } catch (GatewayException e) {
            recordDelegation(request, agent, authMode);
            denyAndThrow(request, startedAt, authMode, e.getCode(), e.getMessage());
        }
        recordDelegation(request, agent, authMode);

        // 3b. Size, before policy and the PII scan, as the chain's size filter runs for
        //     message:send. The scan's cost grows faster than the message, so an oversized one is refused
        //     unread rather than holding this thread.
        java.util.Optional<String> tooLarge =
                com.dvarahq.a2a.core.A2aMessageSize.refusal(request.getParams(), maxMessageLength);
        if (tooLarge.isPresent()) {
            denyAndThrow(request, startedAt, authMode, com.dvarahq.a2a.core.A2aMessageSize.CODE, tooLarge.get());
        }
        // 3c. A push config inside the message is checked, and the peer is given a gateway callback.
        if (inlinePushConfig != null) {
            var pushRefused = inlinePushConfig.govern(request);
            if (pushRefused.isPresent()) {
                denyAndThrow(request, startedAt, authMode, pushRefused.get().code(), pushRefused.get().message());
            }
        }

        // 4. Policy. Fails closed, as the chain's policy filter does: a policy that cannot be
        // compiled, or an evaluation that fails, refuses the stream, audited and recorded like a denial.
        A2aPolicyDecision decision;
        try {
            decision = policyEngine.evaluate(request);
        } catch (RuntimeException e) {
            log.warn("A2A policy evaluation failed for stream to {}: {}", request.getTargetAgentId(), e.getMessage());
            request.setPolicyDecision("DENY");
            denyAndThrow(request, startedAt, authMode, "A2A_POLICY_ERROR", "A2A policy evaluation failed");
            throw e; // unreachable: denyAndThrow always throws
        }
        if (!decision.allowed()) {
            request.setPolicyDecision("DENY");
            denyAndThrow(request, startedAt, authMode, "A2A_POLICY_DENIED",
                    decision.reason() != null ? decision.reason() : "Hop denied by A2A policy");
        }
        request.setPolicyDecision(decision.hasWarnings() ? "WARN" : "ALLOW");

        // 4b. A spent budget cap on the hop's end user or tag, as the filter at 455 checks it for message:send.
        java.util.Optional<com.dvarahq.gateway.core.a2a.A2aResponse> tagCapSpent = hopBudget == null
                ? java.util.Optional.empty() : hopBudget.refusal(request);
        if (tagCapSpent.isPresent()) {
            denyAndThrow(request, startedAt, authMode, tagCapSpent.get().getErrorCode(),
                    tagCapSpent.get().getErrorMessage());
        }

        // 5. PII on the outbound message parts (redact in place, or BLOCK).
        try {
            boolean redacted = A2aStreamText.rewrite(request.getParams(),
                    t -> piiEnforcer.enforceBlob(t, request.getWorkspaceId()));
            // And every string in a data part, as the unary filter does: a stream is checked like a
            // single call, on the way out as on the way back.
            redacted |= A2aStreamText.rewriteData(request.getParams(),
                    t -> piiEnforcer.enforceBlob(t, request.getWorkspaceId()));
            if (redacted) {
                // Name the action that ran, not "REDACT" regardless. See A2aPiiFilter.
                String applied = piiEnforcer.resolvedAction(request.getWorkspaceId()).name();
                request.setPiiAction(applied);
                emit(A2aAuditEvents.PII_DETECTED, request, piiPayload(request, applied, "request"));
            }
        } catch (GatewayException e) {
            if ("PII_DETECTED".equals(e.getCode())) {
                request.setPiiAction("BLOCK");
                emit(A2aAuditEvents.PII_DETECTED, request, piiPayload(request, "BLOCK", "request"));
                denyAndThrow(request, startedAt, authMode, "A2A_PII_DETECTED",
                        "Request blocked: PII detected in message");
            }
            throw e;
        }

        // 5b. This hop appended to its delegation chain and signed for the peer, as the filter at 520 does.
        if (delegation != null) {
            // The guard first, as the filter at 520 runs it for message:send.
            java.util.Optional<com.dvarahq.gateway.core.a2a.A2aResponse> refused = delegation.guard(request);
            if (refused.isPresent()) {
                denyAndThrow(request, startedAt, authMode, refused.get().getErrorCode(), refused.get().getErrorMessage());
            }
            delegation.forward(request);
        }

        // 6. Loop detection.
        A2aLoopDetectionResult loop = loopDetector.evaluate(request);
        if (com.dvarahq.a2a.core.filter.A2aLoopDetectionFilter.isRateLimit(loop)) {
            // Overload, not a loop: its own code, and the session is not killed.
            denyAndThrow(request, startedAt, authMode, com.dvarahq.a2a.core.filter.A2aLoopDetectionFilter.RATE_LIMITED,
                    loop.message());
        }
        if (loop.loopDetected()) {
            if (request.getSessionId() != null) {
                sessionTracker.killSession(request.getWorkspaceId(), request.getSessionId());
            }
            Map<String, Object> lp = intentPayload(request, authMode);
            lp.put("loop_type", loop.loopType());
            lp.put("message", loop.message());
            emit(A2aAuditEvents.LOOP_DETECTED, request, lp);
            denyAndThrow(request, startedAt, authMode, "A2A_LOOP_DETECTED",
                    loop.message() != null ? loop.message() : "Runaway A2A delegation loop detected");
        }

        // 7. Session kill-switch.
        var index = killIndex;
        if (request.getSessionId() != null && (sessionTracker.isKilled(request.getWorkspaceId(), request.getSessionId())
                || (index != null && index.isKilled(request.getWorkspaceId(), request.getSessionId())))) {
            denyAndThrow(request, startedAt, authMode, "A2A_SESSION_KILLED",
                    "A2A session has been killed: " + request.getSessionId());
        }

        // 8. The hop cap and human approval, as the chain runs them for message:send. A hop the
        //    approval rules name waited for a reviewer there and went straight through here.
        if (doorwayControls != null) {
            java.util.Optional<com.dvarahq.gateway.core.a2a.A2aResponse> refusal = doorwayControls.enforceCap(request);
            if (refusal.isPresent()) {
                denyAndThrow(request, startedAt, authMode, refusal.get().getErrorCode(), refusal.get().getErrorMessage());
            }
        }
        // 8b. The session's safety hop budget, after the cap and before approval, as the chain runs it (560).
        //     The place is given back if the stream is refused before it reaches the peer.
        if (delegation != null) {
            java.util.Optional<com.dvarahq.gateway.core.a2a.A2aResponse> overBudget = delegation.reserveHop(request);
            if (overBudget.isPresent()) {
                denyAndThrow(request, startedAt, authMode, overBudget.get().getErrorCode(),
                        overBudget.get().getErrorMessage());
            }
        }
        com.dvarahq.core.enforcement.StreamingPosture posture;
        try {
            if (doorwayControls != null) {
                java.util.Optional<com.dvarahq.gateway.core.a2a.A2aResponse> refusal =
                        doorwayControls.awaitApproval(request);
                if (refusal.isPresent()) {
                    denyAndThrow(request, startedAt, authMode, refusal.get().getErrorCode(),
                            refusal.get().getErrorMessage());
                }
            }

            // 9. Open the peer stream, guard it, and finalize (summary + hop row) at stream end.
            posture = postureProvider == null
                    ? null : postureProvider.resolve(request.getWorkspaceId(), java.util.List.of()).piiOnly();
            // A message into a task this gateway saw finish never reaches the peer.
            if (taskLifecycle != null) {
                java.util.Optional<com.dvarahq.gateway.core.a2a.A2aResponse> terminal =
                        taskLifecycle.refuseMessageToTerminalTask(request);
                if (terminal.isPresent()) {
                    denyAndThrow(request, startedAt, authMode, terminal.get().getErrorCode(),
                            terminal.get().getErrorMessage());
                }
            }
        } catch (RuntimeException | Error e) {
            if (delegation != null) {
                delegation.releaseHop(request);   // Refused before the peer: not a forwarded hop
            }
            throw e;
        }
        if (request.getBusinessTaskId() != null && (request.getBusinessStreamCurrent() == null
                || !request.getBusinessStreamCurrent().getAsBoolean()
                || agent.getAuthMode() == com.dvarahq.gateway.core.a2a.A2aAuthMode.DELEGATED)) {
            denyAndThrow(request, startedAt, authMode, "A2A_BUSINESS_AUTHORITY_REQUIRED",
                    "Current business stream authority and a Gateway-owned peer credential are required");
        }
        Iterator<A2aStreamEvent> upstream = connector.openStream(request);
        if (router != null) {
            upstream = router.remembering(request, upstream);   // The task's follow-ups go to this runtime
        }
        if (extensions != null) {
            upstream = extensions.guard(request, upstream);   // Extension URIs not active, removed
        }
        if (taskLifecycle != null) {
            upstream = taskLifecycle.guard(request, upstream);   // Post-terminal events, auth-required
        }
        // A kill while the stream runs ends it at the next event.
        upstream = A2aSessionKillStreamGuard.guard(upstream, killIndex, killEnforcement,
                request.getWorkspaceId(), request.getSessionId());
        // The finalizer asks the iterator which task the stream belonged to, once the events have named it.
        A2aGuardedSseIterator[] self = new A2aGuardedSseIterator[1];
        A2aGuardedSseIterator guarded = streamingEngine != null && posture != null
                ? new A2aGuardedSseIterator(upstream, streamingEngine, enforcementAuditWriter, posture,
                        streamingTelemetry, request.getWorkspaceId(), properties.getMaxHeldCharacters(),
                        properties.getMaxHeldBytes(), properties.getMaxHeldEvents(),
                        outcome -> finalizeStream(request, startedAt, authMode, outcome, taskOf(self[0], request),
                                contextOf(self[0], request)))
                : new A2aGuardedSseIterator(upstream, piiEnforcer, request.getWorkspaceId(),
                        properties.getScanWindowSize(), properties.getOverlapMargin(),
                        outcome -> finalizeStream(request, startedAt, authMode, outcome, taskOf(self[0], request),
                                contextOf(self[0], request)));
        self[0] = guarded;
        // Keep the end of the task's text, so a resume of it is scanned as a continuation.
        return guarded.carryAcrossResume(streamCarry, request.getTargetAgentId(), messageTaskId(request), false);
    }

    /** The end of each task's streamed text, shared with the task service's resume. */
    private A2aStreamCarry streamCarry = new A2aStreamCarry();

    public void setStreamCarry(A2aStreamCarry streamCarry) {
        this.streamCarry = streamCarry;
    }

    /** The parts of each task's stream this pod has metered, shared with the task service's resume. */
    private A2aTaskStreamLedger taskLedger = new A2aTaskStreamLedger();

    public void setTaskLedger(A2aTaskStreamLedger taskLedger) {
        this.taskLedger = taskLedger;
    }

    /**
     * The hop's conversation: the one the peer's events named, else the caller's message's. A unary hop reads its
     * peer's result the same way; a stream that starts a conversation learns its id only from the peer.
     */
    private static String contextOf(A2aGuardedSseIterator iterator, A2aRequest request) {
        String learned = iterator != null ? iterator.contextId() : null;
        return learned != null ? learned : request.messageContextId();
    }

    private static String taskOf(A2aGuardedSseIterator iterator, A2aRequest request) {
        String learned = iterator != null ? iterator.taskId() : null;
        return learned != null ? learned : messageTaskId(request);
    }

    /** The task a message continues ({@code params.message.taskId}); null for a new task. */
    @SuppressWarnings("unchecked")
    private static String messageTaskId(A2aRequest request) {
        Map<String, Object> params = request.getParams();
        if (params != null && params.get("message") instanceof Map<?, ?> m
                && ((Map<String, Object>) m).get("taskId") instanceof String id && !id.isBlank()) {
            return id;
        }
        return null;
    }

    /**
     * A DELEGATED hop's on-behalf-of token, by fingerprint, and whether it was exchanged or passed
     * through. Written once the credential is resolved; a hop with a verifiable chain is recorded by the
     * chain's check, with the verified digest.
     */
    private void recordDelegation(A2aRequest request, A2aAgent agent, String authMode) {
        if (agent.getAuthMode() == A2aAuthMode.DELEGATED && request.getDelegationChainHeader() == null) {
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

    /** The delegation chain; null runs the doorway without one. */
    private com.dvarahq.a2a.core.delegation.A2aDelegation delegation;

    /** The verifiable delegation chain check; null checks nothing. */
    private com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationCheck verifiedDelegation;

    /** The budget caps scoped to a tag; the paid build's, and null (the open default) checks none. */
    private com.dvarahq.a2a.core.governance.A2aHopBudget hopBudget;

    public void setHopBudget(com.dvarahq.a2a.core.governance.A2aHopBudget hopBudget) {
        this.hopBudget = hopBudget;
    }

    /** Who may use the target agent; null checks nothing. */
    private com.dvarahq.a2a.core.governance.A2aCallerAccess callerAccess;

    public void setCallerAccess(com.dvarahq.a2a.core.governance.A2aCallerAccess callerAccess) {
        this.callerAccess = callerAccess;
    }

    public void setVerifiedDelegation(com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationCheck verifiedDelegation) {
        this.verifiedDelegation = verifiedDelegation;
    }

    public void setDelegation(com.dvarahq.a2a.core.delegation.A2aDelegation delegation) {
        this.delegation = delegation;
    }

    /** The task lifecycle; null where none is wired. */
    private com.dvarahq.a2a.core.tasks.A2aTaskLifecycle taskLifecycle;

    public void setTaskLifecycle(com.dvarahq.a2a.core.tasks.A2aTaskLifecycle taskLifecycle) {
        this.taskLifecycle = taskLifecycle;
    }

    /** The chain's auth, cap and approval steps. */
    private com.dvarahq.a2a.core.A2aDoorwayControls doorwayControls;

    /** The most text one outbound message may carry; set from {@code a2a.limits}. */
    public void setMaxMessageLength(int maxMessageLength) {
        this.maxMessageLength = maxMessageLength;
    }

    public void setDoorwayControls(com.dvarahq.a2a.core.A2aDoorwayControls doorwayControls) {
        this.doorwayControls = doorwayControls;
    }

    /** Null where push governance is not wired (a hand-built service). */
    private com.dvarahq.a2a.core.push.A2aInlinePushConfig inlinePushConfig;

    public void setInlinePushConfig(com.dvarahq.a2a.core.push.A2aInlinePushConfig inlinePushConfig) {
        this.inlinePushConfig = inlinePushConfig;
    }

    /** Null leaves extensions undecided: nothing is sent to the peer in A2A-Extensions. */
    private com.dvarahq.a2a.core.extension.A2aExtensionGovernor extensions;

    public void setExtensions(com.dvarahq.a2a.core.extension.A2aExtensionGovernor extensions) {
        this.extensions = extensions;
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

    /** Records A2A_HOP_DENIED + an error hop row, then throws so the controller emits an error event. */
    private void denyAndThrow(A2aRequest request, long startedAt, String authMode, String code, String message) {
        denyAndThrow(request, startedAt, authMode, code, message, null);
    }

    /** As above, with the refusal's detail (a delegation chain's reason) for the error's {@code data}. */
    private void denyAndThrow(A2aRequest request, long startedAt, String authMode, String code, String message,
                              Map<String, String> detail) {
        Map<String, Object> p = intentPayload(request, authMode);
        p.put("error_code", code);
        p.put("policy_decision", request.getPolicyDecision());
        emitSkillUnresolved(request, p);
        emit(A2aAuditEvents.HOP_DENIED, request, p);
        // Any action having been set means PII was found and acted on. Matching the
        // strings BLOCK and REDACT missed TOKENIZE the moment the action stopped being
        // hard-coded, so a tokenizing workspace's hops were recorded as carrying no PII.
        recordHop(request, startedAt, authMode, 0, true, code, request.getPiiAction() != null, false, 0,
                request.messageContextId());
        throw detail != null ? new GatewayException(code, message, new java.util.LinkedHashMap<>(detail))
                : new GatewayException(code, message);
    }

    /** Stream-end summary audit + metering row (invoked once by the guarded iterator). */
    private void finalizeStream(A2aRequest request, long startedAt, String authMode, A2aGuardedSseIterator.Outcome outcome,
                                String taskId, String contextId) {
        try {
            boolean tooLarge = com.dvarahq.a2a.core.upstream.A2aUpstreamConnector.RESPONSE_TOO_LARGE.equals(outcome.errorCode());
            if (tooLarge) {
                // The gateway cut the peer's stream at its limit: the gateway's decision, recorded as a DENY.
                request.setPolicyDecision("DENY");
            }
            Map<String, Object> p = intentPayload(request, authMode);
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
            // The task this stream belongs to, and its part, so a later resume can name this summary and
            // add to its totals instead of being metered as a new hop.
            String summaryId = Ids.newId();
            if (taskId != null) {
                p.put("task_id", taskId);
                A2aTaskStreamLedger.Totals totals = taskLedger.record(request.getWorkspaceId(),
                        request.getTargetAgentId(), taskId, new A2aTaskStreamLedger.Part(summaryId,
                                outcome.eventCount(), outcome.responseBytes(), outcome.piiEntityCount(),
                                outcome.enforcedGroupCount(), outcome.blocked()));
                p.put("task_part", totals.parts());
            }
            emitSkillUnresolved(request, p);
            emit(summaryId, A2aAuditEvents.STREAM_SUMMARY, request, p);
            // A peer that failed or stalled mid-stream was metered as a good hop (200, no error).
            boolean upstreamFailed = outcome.errorCode() != null
                    && (outcome.errorCode().startsWith("A2A_UPSTREAM") || tooLarge);
            recordHop(request, startedAt, authMode, outcome.blocked() ? 400 : upstreamFailed ? 502 : 200,
                    outcome.blocked() || outcome.errorCode() != null,
                    outcome.errorCode(), request.getPiiAction() != null,
                    outcome.enforcedGroupCount() > 0, outcome.responseBytes(), contextId);   // Bytes, not events
        } catch (com.dvarahq.gateway.core.localstore.RecordNotKeptException e) {
            throw e;   // The stream does not end cleanly without its hop row
        } catch (Exception e) {
            log.warn("Failed to finalize A2A stream summary (session={}): {}",
                    request.getSessionId(), e.getMessage());
        }
    }

    private Map<String, Object> intentPayload(A2aRequest request, String authMode) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("source_agent_id", request.getSourceAgentId());
        p.put("target_agent_id", request.getTargetAgentId());
        p.put("skill", request.getSkill());
        p.put("operation", "message/stream");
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

    private Map<String, Object> piiPayload(A2aRequest request, String action, String side) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("action", action);
        p.put("side", side);
        p.put("source_agent_id", request.getSourceAgentId());
        p.put("target_agent_id", request.getTargetAgentId());
        p.put("session_id", request.getSessionId());
        p.put("trace_id", request.getTraceId());
        com.dvarahq.gateway.core.attribution.CallerAttribution.putOnAudit(p, request.getAttribution(), request.getSessionId());
        return p;
    }

    private void recordHop(A2aRequest request, long startedAt, String authMode, int httpStatus, boolean error,
                           String errorCode, boolean piiInRequest, boolean piiInResponse, long responseBytes,
                           String contextId) {
        try {
            A2aHopRecord hop = A2aHopRecord.builder()
                    .id(Ids.newId())
                    .workspaceId(request.getWorkspaceId())
                    .tags(request.recordedTags())
                    .sessionId(request.getSessionId())
                    // The peer's contextId from the stream's events, else the inbound message's.
                    .contextId(contextId)
                    .traceId(request.getTraceId())
                    .sourceAgentId(request.getSourceAgentId())
                    .targetAgentId(request.getTargetAgentId())
                    .skill(request.getSkill())
                    .operation("message/stream")
                    .principal(request.getPrincipal())
                    .apiKeyId(request.getApiKeyId())
                    .authMode(authMode)
                    .authScheme(com.dvarahq.gateway.core.a2a.A2aSecuritySchemes.schemeUsed(request))
                    .credentialFingerprint(
                            com.dvarahq.gateway.core.a2a.A2aSecuritySchemes.storedCredentialFingerprint(request))
                    .policyDecision(request.getPolicyDecision())
                    .httpStatus(httpStatus)
                    .latencyMs(Math.max(0, System.currentTimeMillis() - startedAt))
                    .responseBytes(responseBytes)
                    .error(error)
                    .errorCode(errorCode)
                    .piiInRequest(piiInRequest)
                    .piiInResponse(piiInResponse)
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
            com.dvarahq.a2a.core.A2aHopMetrics.hop(meterRegistry, hop);   // Q3-03-8
            com.dvarahq.a2a.core.upstream.A2aDelegationRecord.stamp(hop, request);
            hopRepository.save(hop);
        } catch (com.dvarahq.gateway.core.localstore.RecordNotKeptException e) {
            // The stream is not closed as a success when its hop row could not be kept.
            throw e;
        } catch (Exception e) {
            log.warn("Failed to record A2A stream hop row (session={}): {}",
                    request.getSessionId(), e.getMessage());
        }
    }

    /** A2A_SKILL_UNRESOLVED when a control acted on the stream's missing or conflicting skill. */
    private void emitSkillUnresolved(A2aRequest request, Map<String, Object> outcome) {
        Map<String, Object> fields = A2aAuditEvents.skillUnresolvedFields(request);
        if (fields != null) {
            Map<String, Object> p = new java.util.LinkedHashMap<>(outcome);
            p.putAll(fields);
            emit(A2aAuditEvents.SKILL_UNRESOLVED, request, p);
        }
    }

    private void emit(String eventType, A2aRequest request, Map<String, Object> payload) {
        emit(Ids.newId(), eventType, request, payload);
    }

    private void emit(String eventId, String eventType, A2aRequest request, Map<String, Object> payload) {
        try {
            auditWriter.write(new AuditEvent(eventId, Instant.now(),
                    request.getWorkspaceId(), eventType, payload));
        } catch (Exception e) {
            log.warn("Failed to write A2A audit event {} (session={}): {}",
                    eventType, request.getSessionId(), e.getMessage());
        }
    }

    /** Optional; without one the hop is still logged, only not counted. */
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

    public void setMeterRegistry(io.micrometer.core.instrument.MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }
}
