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
package com.dvarahq.a2a.core;

import com.dvarahq.a2a.core.audit.A2aAuditEvents;
import com.dvarahq.gateway.core.a2a.card.A2aCardSignatureVerifier;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aCardTrustState;
import com.dvarahq.gateway.core.a2a.A2aDiscoveryService;
import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.gateway.core.a2a.A2aEndpointTransport;
import com.dvarahq.core.id.Ids;
import com.dvarahq.core.util.TtlLruCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Licensed {@link A2aDiscoveryService}: the governed Agent Card discovery flow.
 *
 * <p>authenticate caller → resolve the workspace-scoped agent → serve the cached
 * {@code /.well-known/agent-card.json} (lazily fetching + caching it when empty or past the TTL,
 * or when {@code forceRefresh}) → filter the advertised skills by the agent's per-workspace allow-list
 * → emit an {@code A2A_CARD_DISCOVERED} audit event. It governs a metadata read, not a delegation
 * hop, so it writes no {@code a2a_hops} row and makes no onward call.</p>
 *
 * <p>The public card is fetched unauthenticated. When it declares an authenticated extended card, that
 * card is fetched with the agent's credential and is the one governed and served; see {@link #extendedCard}. A
 * public-card fetch failure is <b>fail-soft</b> — a stale cached card is served if one exists, else
 * {@code A2A_CARD_UNAVAILABLE} (502).</p>
 *
 * <h2>Where the cached card lives, and why it now lives in two places</h2>
 *
 * <p>The card was cached by writing it back onto the registry row. That works against PostgreSQL and
 * <b>cannot</b> work on a pod serving config from the signed bundle: {@code
 * BundleA2aAgentRepository.save} throws, because a signed bundle is read-only. The failure was
 * guaranteed rather than occasional — the bundle deliberately does not carry {@code agentCard} or
 * {@code cardFetchedAt} (a stale copy in a bundle would compete with the live one), so
 * {@link #isStale} was true on the first discovery call for every agent, every time.
 *
 * <p>So the write-back is now <b>best-effort</b>, and an in-process {@link TtlLruCache} is what
 * actually remembers the card. Tolerating the failed write alone would not have been enough: the row
 * a bundle-backed repository returns is decoded fresh on every read, so without a cache of our own
 * every single request would re-fetch the peer's card — turning a per-TTL fetch into a per-request
 * one. The cache is correctness here, not an optimization.
 *
 * <p><b>Nothing changes where a datasource is present.</b> The row carries the card, so the cache is
 * never consulted, and the write-back succeeds exactly as before.
 */
public class DefaultA2aDiscoveryService implements A2aDiscoveryService {

    private static final Logger log = LoggerFactory.getLogger(DefaultA2aDiscoveryService.class);

    private A2aEndpointTransport transport = A2aEndpointTransport.httpsOnly();
    private static final String WELL_KNOWN_PATH = "/.well-known/agent-card.json";

    /**
     * Agents are registered per workspace and counted in tens, not millions; this is a ceiling against
     * unbounded growth rather than a tuned working set.
     */
    private static final int MAX_CACHED_CARDS = 5_000;

    private final A2aCallerAuthenticator authenticator;
    private final A2aAgentRepository agentRepository;
    private final A2aAuditWriter auditWriter;
    private final RestClient restClient;
    private final A2aDiscoveryProperties properties;
    /** Not final: a test counts the checks, to show an unchanged card is not checked again. */
    A2aCardSignatureVerifier cardVerifier = new A2aCardSignatureVerifier();

    /**
     * The card, remembered in this process.
     *
     * <p>An entry outlives the card's freshness ({@link CachedCard#freshUntil}): it is kept for the freshness
     * plus {@code card-max-ttl-seconds}, so an expired card can be asked about with its {@code ETag} instead of being
     * downloaded again, and is still there to serve if that request fails. {@link #isStale} reads the freshness, not
     * the entry's presence.
     */
    private final TtlLruCache<CachedCard> cardCache;

    /** The read-only registry is a posture, not an incident — say so once, not per request. */
    private final AtomicBoolean readOnlyRegistryWarned = new AtomicBoolean();

    /**
     * What we hold between requests when the registry row cannot hold it for us.
     *
     * <p>And what the peer said about it: until when it is fresh, the validators to ask with once it is not
     * ({@code etag}, {@code lastModified}; null after {@code no-store} or when the peer sent none), the lifetime the
     * peer's headers gave (reused when a 304 carries none), and the signature check of this exact card against
     * {@code verifiedKey}, so an unchanged card is not checked again.
     */
    private record CachedCard(Map<String, Object> card, Instant fetchedAt, Instant freshUntil, String etag,
                              String lastModified, A2aCardFreshness.Lifetime lifetime,
                              A2aCardSignatureVerifier.Result trust, String verifiedKey) {
    }

    public DefaultA2aDiscoveryService(A2aCallerAuthenticator authenticator,
                                         A2aAgentRepository agentRepository,
                                         A2aAuditWriter auditWriter,
                                         RestClient restClient,
                                         A2aDiscoveryProperties properties) {
        this.authenticator = authenticator;
        this.agentRepository = agentRepository;
        this.auditWriter = auditWriter;
        this.restClient = restClient;
        this.properties = properties;
        // The property is a long and the cache takes an int; clamp rather than truncate, so an
        // absurd configured TTL degrades to "very long" instead of silently wrapping to negative
        // and expiring every entry on write.
        this.cardCache = new TtlLruCache<>(MAX_CACHED_CARDS, entrySeconds(
                Math.max(properties.getCardTtlSeconds(), properties.getCardMaxTtlSeconds())));
        this.extendedCache = new TtlLruCache<>(MAX_CACHED_CARDS,
                (int) Math.min(properties.getCardTtlSeconds(), Integer.MAX_VALUE));
    }

    @Override
    public Map<String, Object> discoverCard(String agentId, String rawApiKey, boolean forceRefresh) {
        return discoverCard(agentId, rawApiKey, forceRefresh, null);
    }

    @Override
    public Map<String, Object> discoverCard(String agentId, String rawApiKey, boolean forceRefresh,
                                            String delegatedToken) {
        Caller caller = authenticate(agentId, rawApiKey, delegatedToken);
        String workspaceId = caller.workspaceId();

        A2aAgent agent = agentRepository.findByAgentIdAndWorkspaceId(agentId, workspaceId)
                .orElseThrow(() -> new GatewayException("A2A_AGENT_NOT_FOUND",
                        "No A2A agent '" + agentId + "' registered for this workspace"));
        if (agent.getStatus() != A2aAgentStatus.ACTIVE) {
            throw new GatewayException("A2A_AGENT_UNAVAILABLE",
                    "A2A agent '" + agentId + "' is not active");
        }
        // A card fetched over http:// could be swapped on the wire, and the endpoint it describes is
        // refused for every hop anyway. Nothing is fetched and no cached card is served.
        String transportRefusal = transport.reject(agent.getEndpointUrl());
        if (transportRefusal != null) {
            log.warn("A2A Agent Card refused for its endpoint: agent={} workspace={}", agentId, workspaceId);
            throw new GatewayException(A2aEndpointTransport.REFUSED_CODE, transportRefusal);
        }

        // A runtime the gateway fronts publishes no card: the gateway serves one it makes, marked as its own.
        if (com.dvarahq.a2a.core.runtime.A2aRuntimes.fronted(agent)) {
            return synthesisedCard(workspaceId, agent, caller);
        }

        hydrateFromCache(workspaceId, agent);

        Map<String, Object> card = agent.getAgentCard();
        boolean refreshed = false;
        if (forceRefresh || isStale(workspaceId, agent)) {
            card = fetchAndCache(workspaceId, agent);
            refreshed = true;
        }

        // Verify the card being served and enforce the workspace's trust policy. A card the peer said
        // has not changed keeps the result of its last check.
        A2aCardSignatureVerifier.Result trust = trustOf(workspaceId, agent, card);
        enforceCardTrust(caller, agent, trust, "PUBLIC");
        // A card verified over its v1.0 form is governed on the v1.0 fields alone, the ones that were signed.
        card = governed(card, trust);

        // A2A v1.0 OAuth. Deprecated flows on the peer's card are flagged, or refused when configured.
        List<String> securityWarnings = securityWarnings(agent, card);

        // The card says how the peer expects to be authenticated; the row says what DVARA sends.
        String authFinding = authSchemeFinding(agent, card);

        // A peer may give an authenticated caller a fuller card than the public one. When it says so, the
        // extended card is the one governed: the allow-list filters it, its signature is checked, and it is served.
        Extended extended = extendedCard(workspaceId, agent, card, forceRefresh, delegatedToken, caller.apiKeyId());
        Map<String, Object> served = card;
        A2aCardSignatureVerifier.Result servedTrust = trust;
        if (extended.card() != null) {
            servedTrust = cardVerifier.verify(extended.card(), agent.getAgentPublicKey(), keySetSource(agent));
            enforceCardTrust(caller, agent, servedTrust, "EXTENDED");
            served = governed(extended.card(), servedTrust);
        }

        Map<String, Object> filtered = stampTrust(filterSkills(served, agent.getSkillsAllowList()), servedTrust.state());
        // The card names only the extensions this workspace allows: the gateway passes no other.
        if (extensions != null) {
            filtered = extensions.servedCard(workspaceId, filtered);
        }
        filtered.put(CARD_KIND_KEY, extended.card() != null ? "EXTENDED" : "PUBLIC");
        if (!securityWarnings.isEmpty()) {
            filtered.put(SECURITY_WARNINGS_KEY, securityWarnings);
        }
        if (authFinding != null) {
            filtered.put(AUTH_SCHEME_FINDING_KEY, authFinding);
        }
        emitDiscovered(workspaceId, agent, caller.principal(), caller.apiKeyId(), filtered, refreshed,
                servedTrust.state(), securityWarnings, card, authFinding, extended, trust.state());
        return filtered;
    }

    private record Caller(String workspaceId, String principal, String apiKeyId) {
    }

    /** The runtimes this gateway fronts; none until set, so a runtime agent's card is refused. */
    private com.dvarahq.a2a.core.runtime.A2aRuntimes runtimes = com.dvarahq.a2a.core.runtime.A2aRuntimes.disabled();

    public void setRuntimes(com.dvarahq.a2a.core.runtime.A2aRuntimes runtimes) {
        this.runtimes = com.dvarahq.a2a.core.runtime.A2aRuntimes.orDisabled(runtimes);
    }

    /**
     * The card of a runtime agent: made by its adapter, never fetched, so nothing is sent to the runtime. It is
     * unsigned and says so ({@code x-dvara-signature-trust: UNSIGNED}), its kind is {@code SYNTHESISED}, and the
     * skills allow-list applies as to any card. A runtime this gateway may not call has no card either.
     */
    private Map<String, Object> synthesisedCard(String workspaceId, A2aAgent agent, Caller caller) {
        var refusal = runtimes.refusal(agent);
        if (refusal != null) {
            throw new GatewayException(refusal.code(), refusal.message());
        }
        Map<String, Object> card = runtimes.adapter(agent).card(agent);
        Map<String, Object> filtered = stampTrust(filterSkills(card, agent.getSkillsAllowList()),
                A2aCardTrustState.UNSIGNED);
        filtered.put(CARD_KIND_KEY, "SYNTHESISED");
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("target_agent_id", agent.getAgentId());
            payload.put("principal", caller.principal());
            payload.put("api_key_id", caller.apiKeyId());
            payload.put("advertised_skill_count", filtered.get("skills") instanceof List<?> l ? l.size() : 0);
            payload.put("card_refreshed", false);
            payload.put("card_trust_state", A2aCardTrustState.UNSIGNED.name());
            payload.put("card_kind", "SYNTHESISED");
            payload.put("agent_runtime", String.valueOf(agent.getRuntime().getType()));
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), workspaceId,
                    A2aAuditEvents.CARD_DISCOVERED, payload));
        } catch (Exception e) {
            log.warn("Failed to write A2A_CARD_DISCOVERED audit event: {}", e.getMessage());
        }
        return filtered;
    }

    /** Null serves the peer's extensions as they are. */
    private com.dvarahq.a2a.core.extension.A2aExtensionGovernor extensions;

    public void setExtensions(com.dvarahq.a2a.core.extension.A2aExtensionGovernor extensions) {
        this.extensions = extensions;
    }

    // ---- the authenticated extended Agent Card (A2A v1.0 GetExtendedAgentCard) ----

    /** Which card was served: {@code PUBLIC} or {@code EXTENDED}. */
    static final String CARD_KIND_KEY = "x-dvara-card-kind";

    /** The A2A v1.0 method, declared by {@code capabilities.extendedAgentCard}. */
    static final String V1_METHOD = A2aMethods.Method.GET_EXTENDED_AGENT_CARD.v1Name();   // The one table

    /** The v0.3 method, declared by {@code supportsAuthenticatedExtendedCard}. */
    static final String V03_METHOD = A2aMethods.Method.GET_EXTENDED_AGENT_CARD.v03Name();

    /**
     * What discovery learned about the extended card: the card (null when the public one is served), whether the
     * public card declared one, and why it was not fetched when it was declared but not fetched.
     */
    record Extended(Map<String, Object> card, boolean declared, String skipped, int extendedOnlySkills) {
        static final Extended NONE = new Extended(null, false, null, 0);
    }

    /** Obtains OAuth tokens for agents that use client credentials. Null refuses those agents. */
    private com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth upstreamOAuth;

    /** Who may use an agent; the extended card of a DELEGATED agent is not fetched for a refused caller. */
    private com.dvarahq.a2a.core.governance.A2aCallerAccess callerAccess;

    public void setCallerAccess(com.dvarahq.a2a.core.governance.A2aCallerAccess callerAccess) {
        this.callerAccess = callerAccess;
    }

    public void setUpstreamOAuth(com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth upstreamOAuth) {
        this.upstreamOAuth = upstreamOAuth;
    }

    /** The resolved STORED credentials. Null until set, which resolves none. */
    private com.dvarahq.core.secret.SecretProvider secretProvider;
    private com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver ownedCredentials;

    /**
     * Where a STORED agent's credential is resolved, the same way the registry filter resolves it for a hop
     *.
     */
    public void setCredentials(com.dvarahq.core.secret.SecretProvider secretProvider,
                               com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver ownedCredentials) {
        this.secretProvider = secretProvider;
        this.ownedCredentials = ownedCredentials;
    }

    /**
     * Extended cards, keyed by workspace, agent and a fingerprint of the credential that fetched them. An extended
     * card is disclosed to one authenticated caller; keying it by credential means it is never served to a caller
     * that presented another credential, nor to another workspace. It is never written to the registry row.
     */
    private final TtlLruCache<Map<String, Object>> extendedCache;

    /** The JSON-RPC method for the extended card the public card declares, or null when it declares none. */
    static String extendedMethod(Map<String, Object> publicCard) {
        if (publicCard == null) {
            return null;
        }
        if (publicCard.get("capabilities") instanceof Map<?, ?> caps && truthy(caps.get("extendedAgentCard"))) {
            return V1_METHOD;
        }
        if (truthy(publicCard.get("supportsAuthenticatedExtendedCard"))) {
            return V03_METHOD;
        }
        return null;
    }

    private static boolean truthy(Object value) {
        return Boolean.TRUE.equals(value) || "true".equalsIgnoreCase(String.valueOf(value));
    }

    /**
     * Fetch (or take from the per-credential cache) the extended card the public card declares.
     *
     * <ul>
     *   <li>Not declared: the public card is served.</li>
     *   <li>Declared, but DVARA has no credential to present (no stored credential, no delegated token) or the
     *       agent's auth configuration is refused: the public card is served, and the event says why.</li>
     *   <li>Declared, and the fetch fails: {@code A2A_CARD_UNAVAILABLE}. The peer said the public card is not the
     *       whole story, so serving it would be governing against the wrong card.</li>
     * </ul>
     */
    @SuppressWarnings("unchecked")
    private Extended extendedCard(String workspaceId, A2aAgent agent, Map<String, Object> publicCard,
                                  boolean forceRefresh, String delegatedToken, String callerKeyId) {
        String method = extendedMethod(publicCard);
        if (method == null) {
            return Extended.NONE;
        }
        String refusal = com.dvarahq.a2a.core.upstream.A2aAuthSchemeInjector.refusal(agent);
        if (refusal != null) {
            return new Extended(null, true, "the agent's auth configuration is refused: " + refusal, 0);
        }
        // A DELEGATED agent's card is fetched with an exchanged token; a caller not on its allowed users, or
        // with a refused user token, causes no exchange and gets no extended card.
        if (callerAccess != null && agent.getAuthMode() == com.dvarahq.gateway.core.a2a.A2aAuthMode.DELEGATED
                && delegatedToken != null && !delegatedToken.isBlank()) {
            var refused = callerAccess.admit(com.dvarahq.gateway.core.a2a.A2aRequest.builder()
                    .workspaceId(workspaceId).targetAgentId(agent.getAgentId()).apiKeyId(callerKeyId)
                    .delegatedToken(delegatedToken).operation("GetExtendedAgentCard").build(), agent);
            if (refused.isPresent()) {
                return new Extended(null, true, "the caller may not use the agent (" + refused.get().getErrorCode()
                        + ")", 0);
            }
        }
        String credential = credentialFor(agent, delegatedToken, callerKeyId);
        boolean mtls = agent.getAuthMode() != com.dvarahq.gateway.core.a2a.A2aAuthMode.DELEGATED
                && agent.getAuthScheme() == com.dvarahq.gateway.core.a2a.A2aAuthScheme.MUTUAL_TLS;
        // An AWS_SIGV4 peer: the extended card is fetched signed, as a hop is; no signature, no card.
        com.dvarahq.gateway.core.aws.UpstreamSigV4Signer signer = null;
        if (agent.usesUpstreamSigV4() && agent.getAuthMode() != com.dvarahq.gateway.core.a2a.A2aAuthMode.DELEGATED) {
            try {
                signer = cardSigner(agent);
            } catch (IllegalStateException e) {
                return new Extended(null, true, "the request to the peer cannot be signed with SigV4", 0);
            }
            credential = "sigv4:" + signer.accessKeyId();   // keys the cache by the access key; never sent
        }
        if (credential == null && !mtls) {
            return new Extended(null, true, agent.getAuthMode() == com.dvarahq.gateway.core.a2a.A2aAuthMode.DELEGATED
                    ? "no delegated token to authenticate to the peer with"
                    : agent.usesUpstreamOAuth() ? "no OAuth token to authenticate to the peer with"
                    : "no stored credential to authenticate to the peer with", 0);
        }
        // A mutual-TLS peer is shown the agent's client certificate for the extended card too; one that is
        // missing or unusable means no extended card, and the event says why.
        var certOutcome = com.dvarahq.a2a.core.upstream.A2aClientCertificates.orUnrecorded(clientCertificates)
                .resolve(agent, credential, null);
        if (certOutcome instanceof com.dvarahq.a2a.core.upstream.A2aClientCertificates.Refused refused) {
            return new Extended(null, true, refused.message(), 0);
        }
        com.dvarahq.gateway.core.net.ClientCertificate certificate =
                certOutcome instanceof com.dvarahq.a2a.core.upstream.A2aClientCertificates.Presented presented
                        ? presented.certificate() : null;
        if (certificate != null && peerTls == null) {
            return new Extended(null, true, "this gateway cannot present the agent's client certificate", 0);
        }
        String key = cacheKey(workspaceId, agent.cardCacheKey()) + "#" + fingerprint(credential);
        Map<String, Object> card = forceRefresh ? null : extendedCache.get(key);
        if (card == null) {
            card = fetchExtended(agent, method, signer != null ? null : credential, publicCard, certificate, signer);
            extendedCache.put(key, card);
        }
        return new Extended(card, true, null, extendedOnlySkills(publicCard, card));
    }

    private String credentialFor(A2aAgent agent, String delegatedToken, String callerKeyId) {
        if (agent.getAuthMode() == com.dvarahq.gateway.core.a2a.A2aAuthMode.DELEGATED) {
            if (delegatedToken == null || delegatedToken.isBlank()) {
                return null;
            }
            // The extended card is fetched with the token a hop would send: the caller's exchanged, or passed
            // through by explicit choice. A refusal is recorded and means no extended card.
            var delegated = com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth.orUnwired(upstreamOAuth, secretProvider,
                    ownedCredentials).delegated(agent, delegatedToken, callerKeyId, null);
            return delegated instanceof com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth.Credential credential
                    ? credential.token() : null;
        }
        if (agent.usesUpstreamOAuth()) {
            // The extended card is fetched with the same OAuth token a hop sends; no token, no card. The
            // refusal is recorded; the stored credential reference is never read for such an agent.
            var outcome = (upstreamOAuth != null ? upstreamOAuth
                    : new com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth(null, secretProvider, ownedCredentials, null))
                    .obtain(agent, null);
            return outcome instanceof com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth.Obtained obtained
                    ? obtained.token() : null;
        }
        return com.dvarahq.gateway.core.credential.CredentialReferences
                .resolve(agent.getWorkspaceId(), agent.getCredentialRef(), secretProvider, ownedCredentials)
                .filter(c -> !c.isBlank()).orElse(null);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> fetchExtended(A2aAgent agent, String method, String credential,
                                              Map<String, Object> publicCard,
                                              com.dvarahq.gateway.core.net.ClientCertificate certificate,
                                              com.dvarahq.gateway.core.aws.UpstreamSigV4Signer signer) {
        Map<String, Object> params = new LinkedHashMap<>();
        String tenant = com.dvarahq.gateway.core.a2a.A2aTenants.outbound(agent);
        if (V1_METHOD.equals(method) && tenant != null) {
            params.put("tenant", tenant);
        }
        // A 1.0 card whose first usable interface is HTTP+JSON is asked over REST: GET /extendedAgentCard.
        if (V1_METHOD.equals(method) && com.dvarahq.gateway.core.a2a.A2aPeerProtocol.HTTP_JSON.equals(
                A2aPeerProtocols.select(publicCard, agent.getEndpointUrl(), protocolPolicy).binding())) {
            return fetchExtendedRest(agent, params, credential, certificate, signer);
        }
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("jsonrpc", "2.0");
        envelope.put("id", Ids.newId());
        envelope.put("method", method);
        envelope.put("params", params);
        com.dvarahq.gateway.core.a2a.A2aRequest auth = com.dvarahq.gateway.core.a2a.A2aRequest.builder()
                .resolvedCredential(credential).build();
        Map<String, Object> reply;
        try {
            var spec = restClientFor(agent, certificate).post().uri(agent.getEndpointUrl())
                    // The type of the binding chosen for this peer, and either JSON type back.
                    .contentType(A2aMediaTypes.peerContentType(agent))
                    .accept(org.springframework.http.MediaType.APPLICATION_JSON, A2aMediaTypes.A2A_JSON);
            // Every A2A request names its version (§3.6.1): 1.0 for the 1.0 method, else the peer's version.
            spec = spec.header(A2aProtocolVersions.HEADER, V1_METHOD.equals(method)
                    ? A2aProtocolVersions.V1_0 : A2aProtocolVersions.peerVersion(agent));
            com.dvarahq.a2a.core.upstream.A2aAuthSchemeInjector.authHeaders(agent, auth).forEach(spec::header);
            if (signer != null) {
                spec = spec.attribute(com.dvarahq.gateway.core.aws.UpstreamSigV4Signer.ATTRIBUTE, signer);
            }
            reply = spec.body(envelope).retrieve().body(Map.class);
        } catch (Exception e) {
            throw extendedUnavailable(agent, e.getClass().getSimpleName());
        }
        if (reply == null || reply.get("error") != null || !(reply.get("result") instanceof Map<?, ?> result)
                || result.isEmpty()) {
            throw extendedUnavailable(agent, reply != null && reply.get("error") != null
                    ? "the peer answered with an error" : "the peer returned no card");
        }
        return (Map<String, Object>) result;
    }

    /**
     * The extended card over the HTTP+JSON binding (§ 11.3.4): {@code GET /extendedAgentCard}, the tenant as a
     * query parameter, and the card itself as the answer, with no envelope. An error status is a failed fetch.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> fetchExtendedRest(A2aAgent agent, Map<String, Object> params, String credential,
                                                  com.dvarahq.gateway.core.net.ClientCertificate certificate,
                                                  com.dvarahq.gateway.core.aws.UpstreamSigV4Signer signer) {
        com.dvarahq.gateway.core.a2a.A2aRequest auth = com.dvarahq.gateway.core.a2a.A2aRequest.builder()
                .resolvedCredential(credential).build();
        Map<String, Object> reply;
        try {
            var call = com.dvarahq.a2a.core.upstream.A2aRestBinding.call(
                    A2aMethods.Method.GET_EXTENDED_AGENT_CARD, params);
            var spec = restClientFor(agent, certificate).get().uri(call.uri(agent.getEndpointUrl()))
                    .accept(A2aMediaTypes.A2A_JSON, org.springframework.http.MediaType.APPLICATION_JSON)
                    .header(A2aProtocolVersions.HEADER, A2aProtocolVersions.V1_0);
            com.dvarahq.a2a.core.upstream.A2aAuthSchemeInjector.authHeaders(agent, auth).forEach(spec::header);
            if (signer != null) {
                spec = spec.attribute(com.dvarahq.gateway.core.aws.UpstreamSigV4Signer.ATTRIBUTE, signer);
            }
            reply = spec.retrieve().body(Map.class);
        } catch (Exception e) {
            throw extendedUnavailable(agent, e.getClass().getSimpleName());
        }
        if (reply == null || reply.isEmpty() || reply.get("error") != null) {
            throw extendedUnavailable(agent, reply != null && reply.get("error") != null
                    ? "the peer answered with an error" : "the peer returned no card");
        }
        return reply;
    }

    /** The version policy the extended card's binding is chosen with; the defaults until set. */
    private A2aProtocolVersions protocolPolicy = A2aProtocolVersions.defaults();

    public void setProtocolPolicy(A2aProtocolVersions protocolPolicy) {
        this.protocolPolicy = protocolPolicy != null ? protocolPolicy : A2aProtocolVersions.defaults();
    }

    private static GatewayException extendedUnavailable(A2aAgent agent, String reason) {
        log.warn("A2A extended Agent Card fetch failed for {}: {}", agent.getAgentId(), reason);
        return new GatewayException("A2A_CARD_UNAVAILABLE", "The peer declares an extended Agent Card for '"
                + agent.getAgentId() + "' and it could not be fetched (" + reason + ")");
    }

    /** How many skill ids the extended card has that the public card does not. */
    static int extendedOnlySkills(Map<String, Object> publicCard, Map<String, Object> extended) {
        java.util.Set<String> pub = skillIds(publicCard);
        return (int) skillIds(extended).stream().filter(id -> !pub.contains(id)).count();
    }

    private static java.util.Set<String> skillIds(Map<String, Object> card) {
        java.util.Set<String> ids = new java.util.LinkedHashSet<>();
        if (card != null && card.get("skills") instanceof List<?> skills) {
            for (Object s : skills) {
                if (s instanceof Map<?, ?> m && m.get("id") != null) {
                    ids.add(String.valueOf(m.get("id")));
                }
            }
        }
        return ids;
    }

    /** A SHA-256 of the credential, so the cache key never holds the secret itself. */
    private static String fingerprint(String credential) {
        if (credential == null) {
            return "none";
        }
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(credential.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The served card's note of how this agent's auth disagrees with the card; absent when it agrees. */
    static final String AUTH_SCHEME_FINDING_KEY = "x-dvara-auth-scheme-finding";

    /**
     * Compare the row's auth with the card being served. A disagreement is a warning, never a refusal: the
     * hop still uses the row's scheme, so a configuration that works keeps working. The finding reaches the control plane
     * through the {@code A2A_CARD_DISCOVERED} event, which is how a scheme change on the peer's card shows in the
     * Console after a refresh.
     */
    private String authSchemeFinding(A2aAgent agent, Map<String, Object> card) {
        String finding = com.dvarahq.gateway.core.a2a.A2aSecuritySchemes.authSchemeFinding(agent, card);
        if (finding != null) {
            log.warn("A2A agent {} auth does not match its Agent Card: {}", agent.getAgentId(), finding);
        }
        return finding;
    }

    /** The served card's list of A2A v1.0 security findings; absent when there are none. */
    static final String SECURITY_WARNINGS_KEY = "x-dvara-security-warnings";

    /**
     * What the served card says about A2A v1.0 OAuth. A card declaring the deprecated Implicit or
     * Password flow is <b>flagged</b> by default: a v0.3 peer that still lists them keeps working, and the
     * operator and the caller both see why it is not v1.0-clean. With {@code a2a.discovery.reject-deprecated-oauth-flows}
     * it is refused. A card that requires PKCE this agent's stored credential cannot give is always flagged,
     * because the next hop to it will be refused.
     */
    private List<String> securityWarnings(A2aAgent agent, Map<String, Object> card) {
        List<String> warnings = new java.util.ArrayList<>(
                com.dvarahq.gateway.core.a2a.A2aSecuritySchemes.cardWarnings(card));
        if (!warnings.isEmpty() && properties.isRejectDeprecatedOauthFlows()) {
            throw new GatewayException("A2A_CARD_SECURITY_SCHEME_INVALID",
                    "Agent Card for '" + agent.getAgentId() + "' is not valid for A2A v1.0: " + warnings.getFirst());
        }
        A2aAgent withCard = A2aAgent.builder().agentId(agent.getAgentId()).authScheme(agent.getAuthScheme())
                .authMode(agent.getAuthMode()).oauthFlow(agent.getOauthFlow()).oauthPkce(agent.isOauthPkce())
                .agentCard(card).build();
        String outbound = com.dvarahq.gateway.core.a2a.A2aSecuritySchemes.rejectOutbound(withCard);
        if (outbound != null) {
            warnings.add("Hops to this agent are refused until its configuration changes: " + outbound);
        }
        if (!warnings.isEmpty()) {
            log.warn("A2A Agent Card for {} has {} A2A v1.0 security finding(s): {}",
                    agent.getAgentId(), warnings.size(), warnings);
        }
        return warnings;
    }

    /**
     * A suspended workspace is refused here as on every other A2A doorway, through the chain's
     * own {@code A2aAuthFilter}. Discovery has no A2A operation, so the key's scopes do not govern it.
     */
    private Caller authenticate(String agentId, String rawApiKey, String delegatedToken) {
        if (doorwayControls != null) {
            // The delegated token rides on the probe, so the chain's auth filter refuses the caller's own
            // key in it, as it does on every other doorway.
            com.dvarahq.gateway.core.a2a.A2aRequest probe = com.dvarahq.gateway.core.a2a.A2aRequest.builder()
                    .principal(rawApiKey).targetAgentId(agentId).delegatedToken(delegatedToken).build();
            doorwayControls.authenticate(probe).ifPresent(A2aDoorwayControls::refuse);
            return new Caller(probe.getWorkspaceId(), probe.getPrincipal(), probe.getApiKeyId());
        }
        ApiKey apiKey = authenticator.authenticate(rawApiKey);
        String passthrough = A2aTokenPassthrough.reason(rawApiKey, delegatedToken);
        if (passthrough != null) {
            A2aTokenPassthrough.record(null, apiKey.getWorkspaceId(), apiKey.getId(), agentId, "agent_card", null,
                    passthrough);
            throw A2aTokenPassthrough.refusal(passthrough);
        }
        return new Caller(apiKey.getWorkspaceId(), apiKey.getName(), apiKey.getId());
    }

    /** The chain's auth step. */
    private A2aDoorwayControls doorwayControls;

    /** Whether a peer may be reached over http://. Unset means https:// only. */
    public void setTransport(A2aEndpointTransport transport) {
        this.transport = transport == null ? A2aEndpointTransport.httpsOnly() : transport;
    }

    public void setDoorwayControls(A2aDoorwayControls doorwayControls) {
        this.doorwayControls = doorwayControls;
    }

    /**
     * Refuse a card the agent's trust policy does not accept, and audit why ({@code A2A_CARD_REFUSED}). While a
     * key is pinned for the agent, only a {@code VERIFIED} card is accepted: an {@code INVALID} card (tamper, wrong
     * key), an {@code UNSIGNED} one and a {@code SELF_SIGNED} one (the
     * pinned key could not be read) are all refused. With no pinned key, {@code a2a.discovery.require-signed-cards}
     * refuses any non-{@code VERIFIED} card. Otherwise fail-soft: the card is served with its trust state.
     */
    private void enforceCardTrust(Caller caller, A2aAgent agent, A2aCardSignatureVerifier.Result trust,
                                  String cardKind) {
        if (trust.state() == A2aCardTrustState.VERIFIED) {
            return;
        }
        boolean pinned = agent.getAgentPublicKey() != null && !agent.getAgentPublicKey().isBlank();
        String reason;
        String message;
        if (pinned) {
            reason = trust.state() == A2aCardTrustState.UNSIGNED ? "UNSIGNED_WITH_PINNED_KEY"
                    : trust.state() == A2aCardTrustState.INVALID ? "INVALID_FOR_PINNED_KEY"
                    : "NOT_VERIFIED_BY_PINNED_KEY";
            message = trust.state() == A2aCardTrustState.UNSIGNED
                    ? "A key is pinned for '" + agent.getAgentId() + "', but its Agent Card is unsigned"
                    : trust.state() == A2aCardTrustState.INVALID
                    ? "Agent Card signature is invalid for '" + agent.getAgentId() + "': " + trust.detail()
                    : "A key is pinned for '" + agent.getAgentId() + "', but its Agent Card is " + trust.state()
                            + ", not verified by that key (is the pinned key a JWK?)";
        } else if (properties.isRequireSignedCards()) {
            reason = "SIGNED_CARD_REQUIRED";
            message = "A signed (VERIFIED) Agent Card is required but '" + agent.getAgentId()
                    + "' presented a " + trust.state() + " card";
        } else {
            return;
        }
        emitRefused(caller, agent, trust, cardKind, reason, pinned);
        throw new GatewayException("A2A_CARD_SIGNATURE_INVALID", message);
    }

    /** The audit record of a refused card. Never the card, the key or the signature. */
    private void emitRefused(Caller caller, A2aAgent agent, A2aCardSignatureVerifier.Result trust, String cardKind,
                             String reason, boolean pinned) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("target_agent_id", agent.getAgentId());
            payload.put("principal", caller.principal());
            payload.put("api_key_id", caller.apiKeyId());
            payload.put("card_kind", cardKind);
            payload.put("card_trust_state", trust.state().name());
            payload.put("reason", reason);
            payload.put("key_pinned", pinned);
            payload.put("error_code", "A2A_CARD_SIGNATURE_INVALID");
            if (trust.detail() != null) {
                payload.put("detail", trust.detail());
            }
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(),
                    caller.workspaceId(), A2aAuditEvents.CARD_REFUSED, payload));
        } catch (Exception e) {
            log.warn("Failed to write A2A_CARD_REFUSED audit event: {}", e.getMessage());
        }
    }

    /** The card to govern on: the signed fields when a signature verified, else the card as fetched. */
    private static Map<String, Object> governed(Map<String, Object> card, A2aCardSignatureVerifier.Result trust) {
        return trust.signedCard() != null ? trust.signedCard() : card;
    }

    /**
     * Add the DVARA trust signal to a copy of the served card (never mutates the cached card).
     *
     * <p>The peer's {@code signatures} are not served. They signed the peer's card, and the card served is
     * the governed one: skills filtered, interfaces the gateway's, DVARA fields added. A caller that checked them would
     * find a valid signature that does not match, which reads as tampering. The gateway does not sign the card it
     * serves; {@code x-dvara-signature-trust} carries what it found.
     */
    private static Map<String, Object> stampTrust(Map<String, Object> card, A2aCardTrustState state) {
        Map<String, Object> copy = new LinkedHashMap<>(card);
        copy.remove("signatures");
        copy.put("x-dvara-signature-trust", state.name());
        return copy;
    }

    /** Fetches a card signature's jku for an agent that allows it; null never fetches one. */
    private A2aCardKeySets cardKeySets;

    public void setCardKeySets(A2aCardKeySets cardKeySets) {
        this.cardKeySets = cardKeySets;
    }

    /** The agent's jku source: null unless the operator allowed a key-set fetch for it. */
    private A2aCardSignatureVerifier.KeySetSource keySetSource(A2aAgent agent) {
        return cardKeySets != null ? cardKeySets.sourceFor(agent) : null;
    }

    /** The TLS for each peer; null keeps the card client this service was built with. */
    private com.dvarahq.a2a.core.tls.A2aPeerTls peerTls;
    private java.time.Duration fetchTimeout;
    private final Map<String, RestClient> peerClients = new java.util.concurrent.ConcurrentHashMap<>();

    /** Agent Card fetches use the peer's TLS, with this connect and read timeout. */
    public void setPeerTls(com.dvarahq.a2a.core.tls.A2aPeerTls peerTls, java.time.Duration fetchTimeout) {
        this.peerTls = peerTls;
        this.fetchTimeout = fetchTimeout;
        peerClients.clear();
    }

    private RestClient restClientFor(A2aAgent agent) {
        return restClientFor(agent, null);
    }

    /** {@code certificate} non-null: the client that presents it, kept per agent and certificate. */
    private RestClient restClientFor(A2aAgent agent, com.dvarahq.gateway.core.net.ClientCertificate certificate) {
        var tls = peerTls;
        if (tls == null) {
            return restClient;
        }
        return com.dvarahq.a2a.core.tls.A2aPeerTls.cached(peerClients, tls.clientKey(agent, certificate),
                certificate == null ? null : com.dvarahq.a2a.core.tls.A2aPeerTls.scope(agent),
                () -> restClient.mutate()
                        .requestFactory(tls.requestFactory(agent, certificate, fetchTimeout, fetchTimeout)).build(),
                null);
    }

    /** Signs the card fetches of AWS_SIGV4 agents. Null signs with stored credentials only. */
    private com.dvarahq.a2a.core.upstream.A2aUpstreamSigV4 upstreamSigV4;

    public void setUpstreamSigV4(com.dvarahq.a2a.core.upstream.A2aUpstreamSigV4 upstreamSigV4) {
        this.upstreamSigV4 = upstreamSigV4;
    }

    /**
     * The signer for a card fetch from an AWS_SIGV4 agent, or null for any other agent. Throws when the fetch
     * cannot be signed, so a card is never asked for unsigned.
     */
    private com.dvarahq.gateway.core.aws.UpstreamSigV4Signer cardSigner(A2aAgent agent) {
        if (agent == null || !agent.usesUpstreamSigV4()) {
            return null;
        }
        String stored = agent.getCredentialRef() == null || agent.getCredentialRef().isBlank() ? null
                : com.dvarahq.gateway.core.credential.CredentialReferences
                        .resolve(agent.getWorkspaceId(), agent.getCredentialRef(), secretProvider, ownedCredentials)
                        .orElse(null);
        return com.dvarahq.a2a.core.upstream.A2aUpstreamSigV4.orUnrecorded(upstreamSigV4).signerFor(agent, stored);
    }

    /** Reads and checks mutual-TLS agents' client certificates; null checks them without recording. */
    private com.dvarahq.a2a.core.upstream.A2aClientCertificates clientCertificates;

    public void setClientCertificates(com.dvarahq.a2a.core.upstream.A2aClientCertificates clientCertificates) {
        this.clientCertificates = clientCertificates;
    }

    /**
     * Whether the card must be asked for again.
     *
     * <p>When this process fetched the card, the peer's caching headers decided how long it is fresh
     * ({@link A2aCardFreshness}). A card that came only from the registry row keeps the fixed
     * {@code card-ttl-seconds}, cut to {@code card-max-ttl-seconds}.
     */
    private boolean isStale(String workspaceId, A2aAgent agent) {
        if (agent.getAgentCard() == null || agent.getAgentCard().isEmpty() || agent.getCardFetchedAt() == null) {
            return true;
        }
        CachedCard held = cardCache.get(cacheKey(workspaceId, agent.cardCacheKey()));
        if (held != null && held.fetchedAt().equals(agent.getCardFetchedAt())) {
            return !Instant.now().isBefore(held.freshUntil());
        }
        long ageSeconds = (Instant.now().toEpochMilli() - agent.getCardFetchedAt().toEpochMilli()) / 1000;
        return ageSeconds >= Math.min(properties.getCardTtlSeconds(), properties.getCardMaxTtlSeconds());
    }

    /**
     * Ask the peer for its card, and keep it with what the peer said about caching it.
     *
     * <p>When this process holds the card and the peer gave an {@code ETag} or {@code Last-Modified}, the
     * request is conditional ({@code If-None-Match}, {@code If-Modified-Since}; A2A v1.0.1 §8.6.2). A 304 keeps the
     * held card, its parse and its signature check, and only renews its freshness. A 200 whose body is the card
     * already held is treated the same way. Only a changed body is parsed and its signature checked again.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> fetchAndCache(String workspaceId, A2aAgent agent) {
        // The origin's well-known path, then the endpoint path's (AWS Bedrock AgentCore serves the card there),
        // both on the endpoint's own origin. The second is asked only when the first answered with no card (an error
        // status, a redirect, an empty body); a peer that could not be reached is not asked again.
        // Or the one address the operator gave, which must be on the endpoint's own origin. An address on
        // another origin gives no location, so no card is read from another host.
        java.util.List<String> urls = com.dvarahq.gateway.core.a2a.A2aCardLocations.forAgent(agent);
        if (urls.isEmpty()) {
            throw new GatewayException("A2A_CARD_UNAVAILABLE", agent.getCardUrl() != null
                    ? "Agent card address is not on the endpoint's own origin: " + agent.getCardUrl()
                    : "Agent endpoint URL is malformed: " + agent.getEndpointUrl());
        }
        String url = urls.getFirst();
        String key = cacheKey(workspaceId, agent.cardCacheKey());
        CachedCard held = cardCache.get(key);
        if (held != null && (agent.getAgentCard() == null || !held.fetchedAt().equals(agent.getCardFetchedAt()))) {
            held = null;   // the row carries a different card; its validators would describe another body
        }
        org.springframework.http.ResponseEntity<Map> answer = null;
        for (int i = 0; i < urls.size(); i++) {
            url = urls.get(i);
            boolean last = i == urls.size() - 1;
            try {
                answer = askForCard(agent, url, held);
            } catch (org.springframework.web.client.HttpStatusCodeException e) {
                if (!last) {
                    continue;   // an answer with no card at this location: try the next one
                }
                return staleOrFail(agent, url, e.getMessage());
            } catch (Exception e) {
                return staleOrFail(agent, url, e.getMessage());
            }
            boolean noCard = answer.getStatusCode().value() != 304
                    && (answer.getBody() == null || answer.getBody().isEmpty());
            if (!noCard || last) {
                break;
            }
        }
        org.springframework.http.HttpHeaders headers = answer.getHeaders();
        if (answer.getStatusCode().value() == 304) {
            if (held == null) {
                return staleOrFail(agent, url, "the peer answered 304 to a request that was not conditional");
            }
            return keep(workspaceId, agent, held, headers);
        }
        Map<String, Object> card = answer.getBody();
        // An empty/absent card is as useless as a failed fetch — take the same fail-soft path
        // rather than caching junk or hard-failing over a still-serviceable stale card.
        if (card == null || card.isEmpty()) {
            return staleOrFail(agent, url, "peer returned an empty Agent Card");
        }
        if (held != null && card.equals(held.card())) {
            return keep(workspaceId, agent, held, headers);
        }
        // A card whose structure does not match its version is not cached or served, as a failed fetch is not.
        try {
            com.dvarahq.gateway.core.a2a.card.A2aAgentCard.parse(card);
        } catch (com.dvarahq.gateway.core.a2a.card.A2aAgentCard.Malformed e) {
            return staleOrFail(agent, url, "the peer's Agent Card is malformed: " + e.getMessage());
        }
        Instant fetchedAt = Instant.now();
        A2aCardFreshness.Lifetime lifetime = lifetime(headers, null);
        A2aCardSignatureVerifier.Result trust = cardVerifier.verify(card, agent.getAgentPublicKey(), keySetSource(agent));
        agent.setAgentCard(card);
        agent.setCardFetchedAt(fetchedAt);
        // Persist the trust snapshot for the control plane/registry signal (live enforcement re-verifies).
        agent.setCardTrustState(trust.state());

        // In-process first, so the card survives this request even when the registry cannot take it.
        remember(key, new CachedCard(card, fetchedAt, fetchedAt.plusSeconds(lifetime.seconds()),
                lifetime.store() ? headers.getETag() : null,
                lifetime.store() ? headers.getFirst(org.springframework.http.HttpHeaders.LAST_MODIFIED) : null,
                lifetime, trust, agent.getAgentPublicKey()));
        persistBestEffort(agent);
        return card;
    }

    /** The peer said the held card has not changed: renew its freshness, keep its body and its check. */
    private Map<String, Object> keep(String workspaceId, A2aAgent agent, CachedCard held,
                                     org.springframework.http.HttpHeaders headers) {
        Instant fetchedAt = Instant.now();
        A2aCardFreshness.Lifetime lifetime = lifetime(headers, held.lifetime());
        String etag = headers.getETag() != null ? headers.getETag() : held.etag();
        String lastModified = headers.getFirst(org.springframework.http.HttpHeaders.LAST_MODIFIED) != null
                ? headers.getFirst(org.springframework.http.HttpHeaders.LAST_MODIFIED) : held.lastModified();
        agent.setAgentCard(held.card());
        agent.setCardFetchedAt(fetchedAt);
        if (held.trust() != null) {
            agent.setCardTrustState(held.trust().state());
        }
        remember(cacheKey(workspaceId, agent.cardCacheKey()), new CachedCard(held.card(), fetchedAt,
                fetchedAt.plusSeconds(lifetime.seconds()), lifetime.store() ? etag : null,
                lifetime.store() ? lastModified : null, lifetime, held.trust(), held.verifiedKey()));
        persistBestEffort(agent);
        return held.card();
    }

    /**
     * The bounded lifetime the peer's headers give. A 304 that says nothing about freshness keeps the
     * lifetime the last full answer gave (RFC 9111 §4.3.4: the stored headers are updated, not replaced).
     */
    private A2aCardFreshness.Lifetime lifetime(org.springframework.http.HttpHeaders headers,
                                               A2aCardFreshness.Lifetime previous) {
        long floor = Math.min(properties.getCardMinTtlSeconds(), properties.getCardTtlSeconds());
        A2aCardFreshness.Lifetime lifetime = A2aCardFreshness.of(headers, properties.getCardTtlSeconds(), floor,
                properties.getCardMaxTtlSeconds());
        return !lifetime.fromPeer() && previous != null ? previous : lifetime;
    }

    /** Hold the entry for its freshness plus the ceiling, so it can be revalidated, or served if a refresh fails. */
    private void remember(String key, CachedCard entry) {
        long fresh = Math.max(0, entry.freshUntil().getEpochSecond() - entry.fetchedAt().getEpochSecond());
        cardCache.put(key, entry, entrySeconds(fresh + Math.max(1, properties.getCardMaxTtlSeconds())));
    }

    /**
     * The signature check of the card about to be served. The check of the exact card this process holds is
     * reused while the pinned key is the same, so a card the peer said has not changed is not checked again. Any
     * other card (a new body, one the registry row carried) is checked.
     */
    private A2aCardSignatureVerifier.Result trustOf(String workspaceId, A2aAgent agent, Map<String, Object> card) {
        CachedCard held = cardCache.get(cacheKey(workspaceId, agent.cardCacheKey()));
        if (held != null && held.card() == card && held.trust() != null
                && java.util.Objects.equals(held.verifiedKey(), agent.getAgentPublicKey())) {
            return held.trust();
        }
        A2aCardSignatureVerifier.Result trust = cardVerifier.verify(card, agent.getAgentPublicKey(), keySetSource(agent));
        if (held != null && held.card() == card) {
            remember(cacheKey(workspaceId, agent.cardCacheKey()), new CachedCard(held.card(), held.fetchedAt(),
                    held.freshUntil(), held.etag(), held.lastModified(), held.lifetime(), trust,
                    agent.getAgentPublicKey()));
        }
        return trust;
    }

    /** The cache takes an int; clamp rather than truncate, so an absurd setting means "very long", not negative. */
    private static int entrySeconds(long seconds) {
        return (int) Math.max(1, Math.min(seconds, Integer.MAX_VALUE));
    }

    /**
     * Write the refreshed card back to the registry, and carry on if that is not possible.
     *
     * <p>Serving a card the peer just returned must not depend on a registry write succeeding — the
     * write exists to share the cache across pods and to give the control plane a trust signal, neither of
     * which is what this request is for. On a bundle-served pod it always fails
     * ({@code DataPlaneReadOnly}); that exception escaped uncaught and made A2A
     * discovery unusable there.
     *
     * <p><b>Caught as {@code RuntimeException} rather than by that type on purpose.</b>
     * {@code DataPlaneReadOnly} lives in {@code dvara-gateway-autoconfigure}, and this module reaches the
     * data plane only through {@code dvara-gateway-core} interfaces — naming it here would be the module
     * rule broken to catch an exception. The broad catch is also the honest scope: any failure of an
     * optional write should degrade to "serve the card we have", not to a 500.
     */
    private void persistBestEffort(A2aAgent agent) {
        try {
            // Only the card columns; a full save put back admin edits made during the fetch.
            agentRepository.updateCard(agent.getId(), agent.getAgentCard(), agent.getCardFetchedAt(), agent.getCardTrustState());
        } catch (RuntimeException e) {
            if (readOnlyRegistryWarned.compareAndSet(false, true)) {
                log.warn("A2A agent registry will not accept the refreshed Agent Card ({}). Cards are "
                        + "held in this process for {}s instead, which is the expected posture on a "
                        + "pod serving config from the signed bundle. Discovery is unaffected; the "
                        + "Console's card_trust_state will not update from this pod. Further "
                        + "occurrences will not be logged.",
                        e.getClass().getSimpleName(), properties.getCardTtlSeconds());
            }
        }
    }

    /**
     * Fill in a card the registry row could not carry.
     *
     * <p>Only reached when the row has none — with PostgreSQL it always does, so this is inert
     * there. On a bundle-served pod the row is decoded fresh on every read and never carries one,
     * which is what makes this cache the only thing standing between a TTL'd fetch and a
     * per-request fetch.
     */
    private void hydrateFromCache(String workspaceId, A2aAgent agent) {
        if (agent.getAgentCard() != null && !agent.getAgentCard().isEmpty()) {
            return;
        }
        CachedCard cached = cardCache.get(cacheKey(workspaceId, agent.cardCacheKey()));
        if (cached != null) {
            agent.setAgentCard(cached.card());
            agent.setCardFetchedAt(cached.fetchedAt());
        }
    }

    /**
     * The peer's public card this process holds now, without fetching: the registry row's, else the one held
     * in this process. Null when there is none. The hop path asks this on every hop, so it never calls the peer.
     */
    public A2aPeerProtocols.PeerCard peekCard(A2aAgent agent) {
        if (com.dvarahq.a2a.core.runtime.A2aRuntimes.fronted(agent)) {
            return null;   // A runtime publishes no card; nothing on a hop reads one for it
        }
        if (agent.getAgentCard() != null && !agent.getAgentCard().isEmpty() && agent.getCardFetchedAt() != null) {
            return new A2aPeerProtocols.PeerCard(agent.getAgentCard(), agent.getCardFetchedAt());
        }
        CachedCard cached = cardCache.get(cacheKey(agent.getWorkspaceId(), agent.cardCacheKey()));
        return cached != null ? new A2aPeerProtocols.PeerCard(cached.card(), cached.fetchedAt()) : null;
    }

    /**
     * The peer's public card for a hop: the one held while it is inside the TTL, else fetched and cached the
     * way {@link #discoverCard} does. Null when the endpoint is refused, or the card cannot be fetched and none is held.
     *
     * <p>It works on a copy of the agent, so the hop's own agent is not given a card the rest of the hop never had, and
     * no caller is authenticated: the public card needs none. The choice is about the peer, not the caller.
     */
    public A2aPeerProtocols.PeerCard loadCard(A2aAgent agent) {
        // A runtime publishes no card, so none is fetched from it: the extension check, the protocol choice
        // and anything else that reads a peer's card on a hop sees none.
        if (com.dvarahq.a2a.core.runtime.A2aRuntimes.fronted(agent) || transport.reject(agent.getEndpointUrl()) != null) {
            return null;
        }
        A2aAgent copy = A2aAgent.builder().id(agent.getId()).agentId(agent.getAgentId())
                .workspaceId(agent.getWorkspaceId()).endpointUrl(agent.getEndpointUrl())
                .routedRuntimeId(agent.getRoutedRuntimeId())   // Its card is cached per runtime
                .agentPublicKey(agent.getAgentPublicKey()).agentCard(agent.getAgentCard())
                .cardFetchedAt(agent.getCardFetchedAt()).build();
        hydrateFromCache(agent.getWorkspaceId(), copy);
        if (isStale(agent.getWorkspaceId(), copy)) {
            try {
                fetchAndCache(agent.getWorkspaceId(), copy);
            } catch (RuntimeException e) {
                return null;
            }
        }
        return copy.getAgentCard() == null || copy.getAgentCard().isEmpty() ? null
                : new A2aPeerProtocols.PeerCard(copy.getAgentCard(), copy.getCardFetchedAt());
    }

    /** Workspace-scoped: the same agent id may be registered by more than one workspace. */
    private static String cacheKey(String workspaceId, String agentId) {
        return workspaceId + "/" + agentId;
    }

    /** Serve a stale cached card if we have one; only hard-fail ({@code A2A_CARD_UNAVAILABLE}) with nothing. */
    private Map<String, Object> staleOrFail(A2aAgent agent, String url, String reason) {
        if (agent.getAgentCard() != null && !agent.getAgentCard().isEmpty()) {
            log.warn("A2A card fetch failed for {} ({}); serving stale cached card: {}",
                    agent.getAgentId(), url, reason);
            return agent.getAgentCard();
        }
        log.warn("A2A card fetch failed for {} ({}) with no cached fallback: {}",
                agent.getAgentId(), url, reason);
        throw new GatewayException("A2A_CARD_UNAVAILABLE",
                "Unable to fetch the Agent Card for '" + agent.getAgentId() + "'");
    }

    /** One request for the card at {@code url}: signed for an AWS_SIGV4 agent, conditional when a card is held. */
    @SuppressWarnings("rawtypes")
    private org.springframework.http.ResponseEntity<Map> askForCard(A2aAgent agent, String url, CachedCard held) {
        // A URI, not a template string: the endpoint's path is already encoded (AgentCore's escaped ARN), and a
        // template would encode its '%' again.
        var spec = restClientFor(agent).get().uri(java.net.URI.create(url));
        var signer = cardSigner(agent);
        if (signer != null) {
            spec = spec.attribute(com.dvarahq.gateway.core.aws.UpstreamSigV4Signer.ATTRIBUTE, signer);
        }
        if (held != null && held.etag() != null) {
            spec = spec.header(org.springframework.http.HttpHeaders.IF_NONE_MATCH, held.etag());
        }
        if (held != null && held.lastModified() != null) {
            spec = spec.header(org.springframework.http.HttpHeaders.IF_MODIFIED_SINCE, held.lastModified());
        }
        return spec.retrieve().toEntity(Map.class);
    }

    /** Derive {@code {scheme}://{host}[:{port}]/.well-known/agent-card.json} from the endpoint origin. */
    static String wellKnownUrl(String endpointUrl) {
        String url = com.dvarahq.gateway.core.a2a.A2aCardLocations.atOrigin(endpointUrl);
        if (url == null) {
            throw new GatewayException("A2A_CARD_UNAVAILABLE", "Agent endpoint URL is malformed: " + endpointUrl);
        }
        return url;
    }

    /**
     * When the allow-list is non-empty, keep only the card's skills whose {@code id} is listed.
     * Returns a shallow copy so the cached card is never mutated; a card with no {@code skills}
     * array or an empty/absent allow-list is returned unchanged.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> filterSkills(Map<String, Object> card, List<String> allowList) {
        if (card == null) {
            return Map.of();
        }
        if (allowList == null || allowList.isEmpty() || !(card.get("skills") instanceof List<?> skills)) {
            return card;
        }
        List<Object> kept = new java.util.ArrayList<>();
        for (Object skill : skills) {
            if (skill instanceof Map<?, ?> s && allowList.contains(String.valueOf(((Map<String, Object>) s).get("id")))) {
                kept.add(skill);
            }
        }
        Map<String, Object> copy = new LinkedHashMap<>(card);
        copy.put("skills", kept);
        return copy;
    }

    private void emitDiscovered(String workspaceId, A2aAgent agent, String principal, String apiKeyId,
                                Map<String, Object> filteredCard, boolean refreshed,
                                A2aCardTrustState trustState, List<String> securityWarnings,
                                Map<String, Object> card, String authFinding, Extended extended,
                                A2aCardTrustState publicTrustState) {
        try {
            int skillCount = filteredCard.get("skills") instanceof List<?> s ? s.size() : 0;
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("target_agent_id", agent.getAgentId());
            payload.put("principal", principal);
            payload.put("api_key_id", apiKeyId);
            payload.put("advertised_skill_count", skillCount);
            payload.put("card_refreshed", refreshed);
            payload.put("card_trust_state", trustState.name());
            if (!securityWarnings.isEmpty()) {
                payload.put("card_security_warnings", securityWarnings);
            }
            // What the card declares and whether the row matches it. auth_scheme_checked tells the control plane
            // to record the finding on the agent, and to clear it when this event carries none.
            payload.put("auth_scheme_checked", true);
            payload.put("declared_auth_schemes",
                    com.dvarahq.gateway.core.a2a.A2aSecuritySchemes.declaredSchemes(card).stream()
                            .map(d -> d.type().name()).distinct().toList());
            payload.put("auth_scheme", agent.getAuthScheme() != null ? agent.getAuthScheme().name() : "API_KEY");
            payload.put("auth_mode", agent.getAuthMode() != null ? agent.getAuthMode().name() : "STORED");
            if (authFinding != null) {
                payload.put("auth_scheme_finding", authFinding);
            }
            // Which card was served. card_trust_state is the served card's; the public card's is kept
            // beside it when they differ in kind, and is what the registry row records.
            payload.put("card_kind", extended.card() != null ? "EXTENDED" : "PUBLIC");
            payload.put("extended_card_declared", extended.declared());
            if (extended.skipped() != null) {
                payload.put("extended_card_skipped", extended.skipped());
            }
            if (extended.card() != null) {
                payload.put("public_card_trust_state", publicTrustState.name());
                payload.put("extended_only_skill_count", extended.extendedOnlySkills());
            }
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(),
                    workspaceId, A2aAuditEvents.CARD_DISCOVERED, payload));
        } catch (Exception e) {
            log.warn("Failed to write A2A_CARD_DISCOVERED audit event: {}", e.getMessage());
        }
    }
}
