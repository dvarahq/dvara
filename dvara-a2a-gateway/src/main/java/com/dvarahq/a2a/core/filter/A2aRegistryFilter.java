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
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.core.secret.SecretProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.Optional;

/**
 * Resolves the target agent from the registry and its credential (order 400).
 * Mirrors {@code McpRegistryFilter}. Rejects unknown/non-ACTIVE agents; for STORED auth
 * resolves the agent's {@code credentialRef} through {@code CredentialReferences}, so a
 * workspace-owned agent reaches only its own workspace's credentials; for DELEGATED
 * forwards the caller's on-behalf-of token (requiring it to be present).
 */
public class A2aRegistryFilter implements A2aFilter {

    private static final Logger log = LoggerFactory.getLogger(A2aRegistryFilter.class);

    private final A2aAgentRepository agentRepository;
    private final SecretProvider secretProvider;

    /** Null resolves nothing for a workspace-owned agent. */
    private com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver ownedCredentials;

    public void setOwnedCredentials(com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver ownedCredentials) {
        this.ownedCredentials = ownedCredentials;
    }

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

    /** Null leaves every peer on 0.3 over JSON-RPC. */
    private com.dvarahq.a2a.core.A2aPeerProtocols peerProtocols;

    public void setPeerProtocols(com.dvarahq.a2a.core.A2aPeerProtocols peerProtocols) {
        this.peerProtocols = peerProtocols;
    }

    /** Routes hops to the agent runtime that takes them; null sends every hop to the agent's endpoint. */
    private com.dvarahq.a2a.core.routing.A2aRuntimeRouter router;

    public void setRouter(com.dvarahq.a2a.core.routing.A2aRuntimeRouter router) {
        this.router = router;
    }

    public A2aRegistryFilter(A2aAgentRepository agentRepository, SecretProvider secretProvider) {
        this.agentRepository = agentRepository;
        this.secretProvider = secretProvider;
    }

    @Override
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        Optional<A2aAgent> found =
                agentRepository.findByAgentIdAndWorkspaceId(request.getTargetAgentId(), request.getWorkspaceId());

        if (found.isEmpty()) {
            log.warn("A2A agent not found: agentId={} workspaceId={} trace_id={}",
                    request.getTargetAgentId(), request.getWorkspaceId(), request.getTraceId());
            return A2aErrors.error(404, "A2A_AGENT_NOT_FOUND",
                    "A2A agent not found: " + request.getTargetAgentId());
        }

        A2aAgent agent = found.get();
        if (request.getBusinessTaskId() != null && agent.getAuthMode() == A2aAuthMode.DELEGATED) {
            return A2aErrors.error(403, "A2A_BUSINESS_AUTHORITY_REQUIRED", "A Gateway-owned peer credential is required");
        }
        if (agent.getStatus() != A2aAgentStatus.ACTIVE) {
            log.warn("A2A agent unavailable: agentId={} status={} trace_id={}",
                    request.getTargetAgentId(), agent.getStatus(), request.getTraceId());
            return A2aErrors.error(503, "A2A_AGENT_UNAVAILABLE",
                    "A2A agent is " + agent.getStatus().name().toLowerCase(Locale.ROOT) + ": " + request.getTargetAgentId());
        }

        // An agent served by several agent runtimes: the copy pointed at the one that takes this hop.
        if (router != null) {
            var outcome = router.route(agent, request);
            if (outcome instanceof com.dvarahq.a2a.core.routing.A2aRuntimeRouter.Refused refused) {
                return A2aErrors.error(refused.status(), refused.code(), refused.message());
            }
            agent = ((com.dvarahq.a2a.core.routing.A2aRuntimeRouter.Routed) outcome).agent();
        }

        request.setResolvedAgent(agent);
        // The version and binding for this peer, from its Agent Card. A peer that offers nothing usable is
        // refused at 412, after the audit filter, so the refusal is recorded as a hop.
        // A runtime the gateway fronts has no Agent Card to choose from and is not called over A2A.
        if (peerProtocols != null && !com.dvarahq.a2a.core.runtime.A2aRuntimes.fronted(agent)) {
            agent.setPeerProtocol(peerProtocols.choose(agent));
        }

        // A stored credential, client certificate and SigV4 signer are read here (nothing leaves the gateway);
        // a token from a token endpoint (exchange, client credentials) only by A2aCredentialFilter (437), after the
        // caller check (435), so a caller who may not use the agent never causes a call to a token endpoint.
        Optional<A2aResponse> refused = deferCredentials ? localCredentials(request) : credentials(request);
        return refused.isPresent() ? refused.get() : chain.doFilter(request);
    }

    /** When true, {@link #filter} resolves the agent only; the chain's credential filter does the rest. */
    private boolean deferCredentials;

    public void setDeferCredentials(boolean deferCredentials) {
        this.deferCredentials = deferCredentials;
    }

    /**
     * The peer credential of the resolved agent: a token exchange or passthrough for a DELEGATED agent, an OAuth token,
     * a stored credential, then the client certificate and SigV4 signer. A refusal sends nothing.
     */
    public Optional<A2aResponse> credentials(A2aRequest request) {
        Optional<A2aResponse> refused = upstreamCredentials(request);
        return refused.isPresent() ? refused : localCredentials(request);
    }

    /**
     * The token a DELEGATED agent's hop sends (the caller's exchanged at the token endpoint, or passed through),
     * or an OAuth agent's token from its token endpoint. Run after the caller check.
     */
    public Optional<A2aResponse> upstreamCredentials(A2aRequest request) {
        A2aAgent agent = request.getResolvedAgent();
        if (agent.getAuthMode() == A2aAuthMode.DELEGATED
                && !com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth.carriedByAgentCall(agent, request)) {
            // The caller's token exchanged at the peer's token endpoint, or passed through by explicit choice.
            var delegated = com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth.orUnwired(upstreamOAuth, secretProvider,
                    ownedCredentials).delegated(agent, request.getDelegatedToken(), request.getApiKeyId(),
                    request.getTraceId(), callingAgent(request), request.isCallerSignedIn());
            if (delegated instanceof com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth.Refusal refusal) {
                log.warn("Delegated A2A hop refused: agentId={} code={} trace_id={}", request.getTargetAgentId(),
                        refusal.code(), request.getTraceId());
                return Optional.of(A2aErrors.error(refusal.status(), refusal.code(), refusal.message()));
            }
            com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth.apply(request,
                    (com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth.Credential) delegated);
        } else if (agent.usesUpstreamOAuth()) {
            // The peer credential is a token from the peer's token endpoint. There is no stored token to fall
            // back to: no token refuses the hop here, before anything reaches the peer.
            var outcome = upstreamOAuth == null
                    ? new com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth(null, secretProvider, ownedCredentials, null)
                            .obtain(agent, request.getTraceId())
                    : upstreamOAuth.obtain(agent, request.getTraceId());
            if (outcome instanceof com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth.Refused refused) {
                return Optional.of(A2aErrors.error(502, com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth.FAILED_CODE,
                        refused.message()));
            }
            request.setResolvedCredential(((com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth.Obtained) outcome).token());
        }
        return Optional.empty();
    }

    /** A stored credential, then the client certificate and SigV4 signer: nothing leaves the gateway. */
    public Optional<A2aResponse> localCredentials(A2aRequest request) {
        A2aAgent agent = request.getResolvedAgent();
        if (agent.getAuthMode() != A2aAuthMode.DELEGATED && !agent.usesUpstreamOAuth()
                && agent.getCredentialRef() != null && !agent.getCredentialRef().isBlank()) {
            // A workspace's agent resolves only a credential that workspace owns. The workspace-
            // aware getSecret fell back to the platform credential and the vault by the same name.
            com.dvarahq.gateway.core.credential.CredentialReferences
                    .resolve(agent.getWorkspaceId(), agent.getCredentialRef(), secretProvider, ownedCredentials)
                    .ifPresent(request::setResolvedCredential);
        }
        // The client certificate a mutual-TLS peer is shown, read from the resolved credential. A peer that
        // needs one and would get none, or one that cannot be used, refuses the hop before anything is sent.
        var certRefused = com.dvarahq.a2a.core.upstream.A2aClientCertificates.orUnrecorded(clientCertificates)
                .apply(request);
        if (certRefused != null) {
            return Optional.of(A2aErrors.error(502, certRefused.code(), certRefused.message()));
        }
        // An AWS_SIGV4 peer gets every request signed; credentials that cannot be had refuse the hop here.
        var sigv4Refused = com.dvarahq.a2a.core.upstream.A2aUpstreamSigV4.orUnrecorded(upstreamSigV4).apply(request);
        if (sigv4Refused != null) {
            return Optional.of(A2aErrors.error(502, com.dvarahq.a2a.core.upstream.A2aUpstreamSigV4.FAILED_CODE,
                    sigv4Refused.message()));
        }
        return Optional.empty();
    }

    /** The calling agent the gateway verified: the verified chain's last agent, else the key's bound agent. */
    public static String callingAgent(A2aRequest request) {
        return request.getSourceAgentId() != null ? request.getSourceAgentId() : request.getBoundAgentId();
    }

    @Override
    public int order() {
        return 400;
    }
}
