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

import com.dvarahq.a2a.core.filter.A2aAuditFilter;
import com.dvarahq.a2a.core.filter.A2aAuthFilter;
import com.dvarahq.a2a.core.filter.A2aLoopDetectionFilter;
import com.dvarahq.a2a.core.filter.A2aPiiFilter;
import com.dvarahq.a2a.core.filter.A2aPolicyFilter;
import com.dvarahq.a2a.core.filter.A2aRegistryFilter;
import com.dvarahq.a2a.core.filter.A2aSessionRecordingFilter;
import com.dvarahq.a2a.core.governance.DefaultA2aLoopDetector;
import com.dvarahq.a2a.core.governance.DefaultA2aPolicyEngine;
import com.dvarahq.a2a.core.governance.DefaultA2aSessionTracker;
import com.dvarahq.a2a.core.upstream.A2aUpstreamConnector;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aDiscoveryService;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aHopRepository;
import com.dvarahq.gateway.core.a2a.A2aLoopDetector;
import com.dvarahq.gateway.core.a2a.A2aPolicyEngine;
import com.dvarahq.gateway.core.a2a.A2aPolicyRepository;
import com.dvarahq.gateway.core.a2a.A2aGatewayService;
import com.dvarahq.gateway.core.a2a.A2aSessionTracker;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.secret.SecretProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.web.client.RestClient;

import java.util.List;

/**
 * Auto-configuration for the A2A governance plane's filter chain. Mirrors
 * {@code McpGatewayAutoConfiguration}. It needs no licence: an install without one
 * is limited by the install-wide call band in {@code A2aCapFilter}, not by a missing plane.
 *
 * <p>Assembles the {@link DefaultA2aGatewayService} from all registered {@link A2aFilter}
 * beans (ordered by {@link A2aFilter#order()}). The chain: auth (100) → registry (400) →
 * <b>audit (410)</b> → delegation chain (415) → session kill (420) → <b>policy (450) → PII (500) →
 * delegation (520) → loop (525)</b> → cap (550) →
 * [approval (600)] →
 * <b>session-record (900)</b> → upstream connector (1000, terminal). The audit filter sits
 * just after registry so the resolved agent + auth mode are known, and wraps every governance
 * filter so it observes both allowed and denied outcomes. A2A-native policy engine, loop detector,
 * and session tracker override the NoOps via {@code @Primary}.</p>
 */
@AutoConfiguration
@org.springframework.context.annotation.Import(com.dvarahq.a2a.core.push.A2aPushConfiguration.class)
@EnableConfigurationProperties({A2aDiscoveryProperties.class,
        com.dvarahq.a2a.core.streaming.A2aStreamingProperties.class,
        A2aLimitsProperties.class, A2aResponseLimitsProperties.class,
        com.dvarahq.a2a.core.delegation.A2aDelegationProperties.class,
        com.dvarahq.a2a.core.tls.A2aTlsProperties.class, A2aProtocolProperties.class,
        com.dvarahq.a2a.core.extension.A2aExtensionProperties.class,
        com.dvarahq.a2a.core.runtime.A2aRuntimeProperties.class})
public class A2aGatewayAutoConfiguration {

    /** Service tokens as the caller on every A2A doorway; absent, none is accepted. */
    private final org.springframework.beans.factory.ObjectProvider<
            com.dvarahq.gateway.core.auth.ServiceTokenVerifier> serviceTokens;

    @org.springframework.beans.factory.annotation.Autowired
    public A2aGatewayAutoConfiguration(org.springframework.beans.factory.ObjectProvider<
            com.dvarahq.gateway.core.auth.ServiceTokenVerifier> serviceTokens) {
        this.serviceTokens = serviceTokens;
    }

    /** For a test that builds one bean by hand: no service tokens. */
    public A2aGatewayAutoConfiguration() {
        this(null);
    }

    private com.dvarahq.gateway.core.auth.ServiceTokenVerifier serviceTokens() {
        return serviceTokens == null ? null : serviceTokens.getIfAvailable();
    }

    /** An A2A caller authenticator that also accepts service tokens (C-AUTH). */
    private A2aCallerAuthenticator callers(ApiKeyRepository apiKeys, com.dvarahq.core.audit.AuditWriter audit) {
        A2aCallerAuthenticator authenticator = new A2aCallerAuthenticator(apiKeys, audit);
        authenticator.setServiceTokens(serviceTokens());
        return authenticator;
    }

    /**
     * The A2A versions the gateway serves: 0.3, and 1.0 while {@code a2a.protocol.serve-v1} is on (the default
     * ). The plane's version filter reads requests with it.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public A2aProtocolVersions a2aProtocolVersions(A2aProtocolProperties properties) {
        if (!properties.isServeV1()) {
            org.slf4j.LoggerFactory.getLogger(A2aGatewayAutoConfiguration.class).info(
                    "a2a.protocol.serve-v1 is off: the A2A plane serves 0.3 only. A 1.0 request is refused with "
                    + "VersionNotSupportedError, and every peer is called at 0.3.");
        }
        return new A2aProtocolVersions(properties.isServeV1());
    }

    /**
     * The HTTP status of a JSON-RPC error on {@code /a2a}: 200 by default, the refusal's own status with
     * {@code a2a.protocol.json-rpc-error-status=refusal}.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public A2aRpcErrorStatus a2aRpcErrorStatus(A2aProtocolProperties properties) {
        if (properties.getJsonRpcErrorStatus() == A2aRpcErrorStatus.Mode.REFUSAL) {
            org.slf4j.LoggerFactory.getLogger(A2aGatewayAutoConfiguration.class).info(
                    "a2a.protocol.json-rpc-error-status is 'refusal': a JSON-RPC error on /a2a is answered with the "
                    + "refusal's HTTP status, which an A2A SDK client reads as a transport failure.");
        }
        return new A2aRpcErrorStatus(properties.getJsonRpcErrorStatus());
    }

    /**
     * Signs the Agent Card the gateway serves with the active key from the config bundle, and answers the key
     * set at {@code /a2a/.well-known/jwks.json}. With no key repository (no bundle) or no active key, the card is served
     * unsigned and the key set is empty.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public A2aServedCardSigning a2aServedCardSigning(
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.gateway.core.a2a.card.A2aCardSigningKeyRepository> keys,
            @org.springframework.beans.factory.annotation.Value("${dvara.encryption.master-password:}")
            String masterPassword,
            org.springframework.beans.factory.ObjectProvider<A2aAuditWriter> auditWriter,
            org.springframework.beans.factory.ObjectProvider<A2aCardClearKeys> clearKeys) {
        A2aServedCardSigning signing =
                new A2aServedCardSigning(keys.getIfAvailable(), masterPassword, auditWriter.getIfAvailable(), null);
        signing.setClearKeys(clearKeys.getIfAvailable());   // Keys read from a file, held in memory
        return signing;
    }

    /**
     * Fetches a peer card signature's {@code jku}, for an agent the operator allowed it for, through the
     * registered-upstream egress check, within the card fetch timeout.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public A2aCardKeySets a2aCardKeySets(
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.net.RegisteredUpstreamEgress> egress,
            A2aDiscoveryProperties discoveryProperties) {
        return new A2aCardKeySets(upstreamEgress(egress),
                java.time.Duration.ofSeconds(Math.max(1, discoveryProperties.getFetchTimeoutSeconds())), null);
    }

    /**
     * The TLS of every connection to an A2A peer: the lowest version offered ({@code a2a.tls.min-version},
     * TLS 1.3 by default, as on the LLM plane) and an agent's own trust store ({@code a2a.tls.agents.<agentId>.*}).
     * A trust store that cannot be read stops startup.
     *
     * <p>Every connection it makes checks the address connected to. A test context registers a
     * {@link com.dvarahq.gateway.core.net.RegisteredUpstreamEgress} bean to let its loopback peers through; an
     * application has none, and gets the standard check.</p>
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public com.dvarahq.a2a.core.tls.A2aPeerTls a2aPeerTls(com.dvarahq.a2a.core.tls.A2aTlsProperties properties,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.net.RegisteredUpstreamEgress> egress) {
        return new com.dvarahq.a2a.core.tls.A2aPeerTls(properties, upstreamEgress(egress));
    }

    static com.dvarahq.gateway.core.net.RegisteredUpstreamEgress upstreamEgress(
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.net.RegisteredUpstreamEgress> egress) {
        return egress.getIfAvailable(() -> com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.STANDARD);
    }

    @Bean
    @Primary
    public A2aGatewayService licensedA2aGatewayService(List<A2aFilter> filters) {
        return new DefaultA2aGatewayService(filters);
    }

    // --- A2A-native governance engines (override the NoOps under a license). ---

    @Bean
    @Primary
    public A2aLoopDetector a2aLoopDetector(
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.session.LoopHistoryStore> history,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.session.LoopSettings> settings) {
        var detector = new DefaultA2aLoopDetector();
        detector.setHistoryStore(history.getIfAvailable());   // The history every gateway shares
        detector.setSettings(settings.getIfUnique());         // The settings MCP's loop guard uses
        return detector;
    }

    @Bean
    @Primary
    public A2aSessionTracker a2aSessionTracker(
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.a2a.A2aSessionKillStore> killStore,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.a2a.core.governance.A2aSessionKillStores> combine,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.session.SessionKillIndex> killIndex) {
        // A datasource saves kills for every pod, and the revocation deny-list brings the control plane's
        // kills to a gateway with no database. A gateway can have both; a kill in either counts.
        // The fleet's kill stores are the paid build's (a2a-gateway-paid combines them into one primary store);
        // with none, a kill counts on this gateway only.
        var stores = combine.getIfAvailable();
        var tracker = new DefaultA2aSessionTracker(
                stores == null ? null : stores.combine(killStore.orderedStream().toList()));
        // A kill made here also stops the session's model calls and tool calls on this gateway.
        tracker.setKillIndex(killIndex.getIfAvailable());
        return tracker;
    }

    @Bean
    @Primary
    public A2aPolicyEngine licensedA2aPolicyEngine(A2aPolicyRepository policyRepository,
            org.springframework.beans.factory.ObjectProvider<DefaultA2aPolicyEngine.ProvenanceLabels> labels) {
        return new DefaultA2aPolicyEngine(policyRepository, labels.getIfAvailable());
    }

    /**
     * The version and binding for each peer, chosen from its Agent Card and kept for the card TTL. The cards
     * come from the discovery service's cache, fetched there when missing; looked up when a hop asks, so the two beans
     * need no order.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public A2aPeerProtocols a2aPeerProtocols(A2aProtocolVersions a2aProtocolVersions,
                                             A2aDiscoveryProperties discoveryProperties,
                                             org.springframework.beans.factory.ObjectProvider<A2aDiscoveryService> discovery) {
        A2aPeerProtocols protocols = new A2aPeerProtocols(a2aProtocolVersions, new A2aPeerProtocols.CardSource(
                agent -> discovery.getIfAvailable() instanceof DefaultA2aDiscoveryService d ? d.peekCard(agent) : null,
                agent -> discovery.getIfAvailable() instanceof DefaultA2aDiscoveryService d ? d.loadCard(agent) : null),
                discoveryProperties.getCardTtlSeconds());
        protocols.setRequireSignedCards(discoveryProperties.isRequireSignedCards());
        return protocols;
    }

    /**
     * Routes each hop to an agent served by several agent runtimes: a new task to any runtime that is not
     * draining, a follow-up to the runtime that holds the task. Which runtime holds a task is kept in the embedded
     * cluster when there is one (else in this process), for {@code dvara.a2a.routing.task-lifetime} (a day) after it
     * was learned, and asked of the control plane on a miss.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public com.dvarahq.a2a.core.routing.A2aRuntimeRouter a2aRuntimeRouter(
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.gateway.core.a2a.routing.A2aTaskRuntimeStore> store,
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.gateway.core.a2a.routing.A2aTaskRuntimeLookup> lookup,
            A2aPeerProtocols a2aPeerProtocols,
            @org.springframework.beans.factory.annotation.Value("${dvara.a2a.routing.task-lifetime:P1D}") String lifetime) {
        var router = new com.dvarahq.a2a.core.routing.A2aRuntimeRouter(
                store.getIfAvailable(() -> com.dvarahq.gateway.core.a2a.routing.A2aTaskRuntimeStore.inProcess(
                        org.springframework.boot.convert.DurationStyle.detectAndParse(lifetime))),
                lookup.getIfAvailable(() -> com.dvarahq.gateway.core.a2a.routing.A2aTaskRuntimeLookup.NONE));
        router.setOnCopy(copy -> copy.setPeerProtocol(a2aPeerProtocols.choose(copy)));
        return router;
    }

    /**
     * The hop's A2A extensions: active only when the caller asks for one, the workspace allows it
     * ({@code a2a.extensions.allowed}, else the fleet default, empty) and the peer's card declares it. The card's
     * declarations come from the same cached card the peer-protocol choice reads.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public com.dvarahq.a2a.core.extension.A2aExtensionGovernor a2aExtensionGovernor(
            com.dvarahq.a2a.core.extension.A2aExtensionProperties properties,
            WorkspaceRepository workspaceRepository, A2aAuditWriter auditWriter, A2aPeerProtocols a2aPeerProtocols) {
        return new com.dvarahq.a2a.core.extension.A2aExtensionGovernor(
                com.dvarahq.gateway.core.a2a.A2aExtensionAllowList.parse(properties.getAllowed()),
                workspaceRepository, auditWriter, a2aPeerProtocols::declaredExtensions, java.time.Clock.systemUTC());
    }

    /** Order 413: the hop's extensions. */
    @Bean
    public A2aFilter a2aExtensionFilter(com.dvarahq.a2a.core.extension.A2aExtensionGovernor a2aExtensionGovernor) {
        return new com.dvarahq.a2a.core.filter.A2aExtensionFilter(a2aExtensionGovernor);
    }

    // --- Agent Card discovery. ---

    @Bean
    @Primary
    public A2aDiscoveryService licensedA2aDiscoveryService(
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.core.audit.AuditWriter> sharedAuditWriter,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.a2a.core.governance.A2aCallerAccess> callerAccess,
            ApiKeyRepository apiKeyRepository,
            A2aAgentRepository agentRepository,
            A2aAuditWriter auditWriter,
            A2aDiscoveryProperties discoveryProperties,
            com.dvarahq.a2a.core.A2aDoorwayControls doorwayControls,
            SecretProvider secretProvider,
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver> ownedCredentials,
            com.dvarahq.gateway.core.a2a.A2aEndpointTransport a2aEndpointTransport,
            A2aResponseLimitsProperties responseLimits,
            com.dvarahq.a2a.core.tls.A2aPeerTls a2aPeerTls,
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.gateway.core.net.RegisteredUpstreamEgress> egress,
            com.dvarahq.a2a.core.extension.A2aExtensionGovernor a2aExtensionGovernor,
            A2aProtocolVersions a2aProtocolVersions,
            A2aHopTracing a2aHopTracing,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth> upstreamOAuth,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.a2a.core.upstream.A2aUpstreamSigV4> upstreamSigV4,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.a2a.core.upstream.A2aClientCertificates> clientCertificates,
            org.springframework.beans.factory.ObjectProvider<A2aCardKeySets> cardKeySets,
            com.dvarahq.a2a.core.runtime.A2aRuntimes a2aRuntimes) {
        int timeout = discoveryProperties.getFetchTimeoutSeconds();
        // The card URL is caller-supplied. SimpleClientHttpRequestFactory followed a redirect on
        // GET, so a registered agent could send discovery to an address the egress check refuses.
        // And the address connected to is checked. (Card reads go through a2aPeerTls, which does the same.)
        RestClient cardClient = RestClient.builder()
                .requestFactory(upstreamEgress(egress).http()
                        .connectTimeout(java.time.Duration.ofSeconds(timeout))
                        .readTimeout(java.time.Duration.ofSeconds(timeout))
                        .build().requestFactory())
                // A peer's card is held to the plane's whole-answer limit; a larger one is unavailable.
                .requestInterceptor(new com.dvarahq.gateway.core.aws.UpstreamSigV4Interceptor())
                .requestInterceptor(new com.dvarahq.gateway.core.net.ResponseLimitInterceptor(
                        new com.dvarahq.gateway.core.net.ResponseLimits(responseLimits.getMaxBodyBytes(), 0)))
                // A card fetched for a request is part of its trace.
                .requestInterceptor(a2aHopTracing.interceptor())
                .build();
        var service = new DefaultA2aDiscoveryService(
                callers(apiKeyRepository, sharedAuditWriter.getIfAvailable()), agentRepository, auditWriter,
                cardClient, discoveryProperties);
        service.setDoorwayControls(doorwayControls);
        service.setCredentials(secretProvider, ownedCredentials.getIfAvailable());   // The extended card
        service.setTransport(a2aEndpointTransport);
        service.setPeerTls(a2aPeerTls, java.time.Duration.ofSeconds(timeout));
        service.setExtensions(a2aExtensionGovernor);
        service.setProtocolPolicy(a2aProtocolVersions);                               // The extended card's binding
        service.setUpstreamOAuth(upstreamOAuth.getIfAvailable());
        service.setUpstreamSigV4(upstreamSigV4.getIfAvailable());
        service.setCallerAccess(callerAccess.getIfAvailable());   // No exchange for a refused caller
        service.setClientCertificates(clientCertificates.getIfAvailable());
        service.setCardKeySets(cardKeySets.getIfAvailable());
        service.setRuntimes(a2aRuntimes);   // The card the gateway makes for a runtime agent
        return service;
    }

    // --- message/stream (SSE) governance. ---

    @Bean
    @Primary
    public com.dvarahq.gateway.core.a2a.A2aStreamingService licensedA2aStreamingService(
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.core.audit.AuditWriter> sharedAuditWriter,
            ApiKeyRepository apiKeyRepository,
            A2aAgentRepository agentRepository,
            SecretProvider secretProvider,
            A2aPolicyEngine policyEngine,
            PiiEnforcer piiEnforcer,
            A2aLoopDetector loopDetector,
            A2aSessionTracker sessionTracker,
            A2aAuditWriter auditWriter,
            A2aHopRepository hopRepository,
            com.dvarahq.a2a.core.streaming.A2aStreamingProperties streamingProperties,
            com.dvarahq.core.enforcement.StreamingEnforcementEngine streamingEngine,
            com.dvarahq.core.enforcement.StreamingPostureProvider postureProvider,
            com.dvarahq.core.audit.AuditWriter enforcementAuditWriter,
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.core.enforcement.StreamingEnforcementTelemetry> streamingTelemetry,
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver> ownedCredentials,
            com.dvarahq.a2a.core.A2aDoorwayControls doorwayControls,
            A2aLimitsProperties limits,
            com.dvarahq.a2a.core.delegation.A2aDelegation delegation,
            org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterRegistry,
            com.dvarahq.a2a.core.tasks.A2aTaskLifecycle taskLifecycle,
            com.dvarahq.a2a.core.streaming.A2aStreamCarry streamCarry,
            com.dvarahq.a2a.core.streaming.A2aTaskStreamLedger taskLedger,
            com.dvarahq.gateway.core.a2a.A2aEndpointTransport a2aEndpointTransport,
            com.dvarahq.a2a.core.push.A2aInlinePushConfig a2aInlinePushConfig,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.session.SessionKillIndex> killIndex,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.session.SessionKillEnforcement> killEnforcement,
            com.dvarahq.gateway.core.net.ResponseLimitResolver a2aResponseLimitResolver,
            com.dvarahq.a2a.core.tls.A2aPeerTls a2aPeerTls,
            A2aPeerProtocols a2aPeerProtocols,
            com.dvarahq.a2a.core.extension.A2aExtensionGovernor a2aExtensionGovernor,
            A2aHopTracing a2aHopTracing,
            com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationCheck a2aVerifiedDelegationCheck,
            com.dvarahq.a2a.core.governance.A2aCallerAccess a2aCallerAccess,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth> upstreamOAuth,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.a2a.core.upstream.A2aUpstreamSigV4> upstreamSigV4,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.a2a.core.governance.A2aHopBudget> hopBudget,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.a2a.core.upstream.A2aClientCertificates> clientCertificates,
            com.dvarahq.a2a.core.routing.A2aRuntimeRouter a2aRuntimeRouter) {
        if (!streamingProperties.isEnabled()) {
            // Say so once, so an operator can see the switch took effect.
            org.slf4j.LoggerFactory.getLogger(A2aGatewayAutoConfiguration.class).warn(
                    "A2A streaming is turned off (a2a.streaming.enabled=false): message:stream and "
                            + "tasks:resubscribe are refused with {}; message:send and unary task calls are served.",
                    com.dvarahq.a2a.core.streaming.A2aStreamingProperties.DISABLED_CODE);
        }
        var streamConnector = new com.dvarahq.a2a.core.streaming.A2aStreamingConnector(streamingProperties,
                a2aEndpointTransport, a2aResponseLimitResolver);
        streamConnector.setPeerTls(a2aPeerTls);
        streamConnector.setTracing(a2aHopTracing);
        var service = new com.dvarahq.a2a.core.streaming.DefaultA2aStreamingService(
                callers(apiKeyRepository, sharedAuditWriter.getIfAvailable()), agentRepository, secretProvider,
                policyEngine, piiEnforcer, loopDetector, sessionTracker, auditWriter, hopRepository,
                streamConnector,
                streamingProperties, streamingEngine, postureProvider, enforcementAuditWriter,
                streamingTelemetry.getIfAvailable(() ->
                        com.dvarahq.core.enforcement.StreamingEnforcementTelemetry.NOOP));
        service.setOwnedCredentials(ownedCredentials.getIfAvailable());
        service.setUpstreamOAuth(upstreamOAuth.getIfAvailable());
        service.setUpstreamSigV4(upstreamSigV4.getIfAvailable());
        service.setClientCertificates(clientCertificates.getIfAvailable());
        service.setDoorwayControls(doorwayControls);
        service.setMaxMessageLength(limits.getMaxMessageLength());
        service.setInlinePushConfig(a2aInlinePushConfig);
        service.setDelegation(delegation);
        service.setMeterRegistry(meterRegistry.getIfAvailable());         // Q3-03-8
        service.setTaskLifecycle(taskLifecycle);
        service.setStreamCarry(streamCarry);
        service.setTaskLedger(taskLedger);
        service.setKillIndex(killIndex.getIfAvailable(), killEnforcement.getIfAvailable());
        service.setPeerProtocols(a2aPeerProtocols);
        service.setRouter(a2aRuntimeRouter);
        service.setExtensions(a2aExtensionGovernor);
        service.setVerifiedDelegation(a2aVerifiedDelegationCheck);
        service.setCallerAccess(a2aCallerAccess);
        service.setHopBudget(hopBudget.getIfAvailable());                 // The paid build's
        return service;
    }

    /**
     * The parts of each task's stream this pod has metered, so a resume of the task is a continuation: not a
     * new hop for the cap, and summarised with the task's totals. One instance, shared by both streaming doorways.
     */
    @Bean
    public com.dvarahq.a2a.core.streaming.A2aTaskStreamLedger a2aTaskStreamLedger() {
        return new com.dvarahq.a2a.core.streaming.A2aTaskStreamLedger();
    }

    /**
     * The end of each task's streamed text, held in this pod, so a resumed stream
     * ({@code tasks/resubscribe}) is scanned as a continuation. One instance, shared by both streaming doorways.
     */
    @Bean
    public com.dvarahq.a2a.core.streaming.A2aStreamCarry a2aStreamCarry(
            com.dvarahq.a2a.core.streaming.A2aStreamingProperties streamingProperties) {
        return new com.dvarahq.a2a.core.streaming.A2aStreamCarry(streamingProperties.getResumeCarryCharacters());
    }

    // --- Task lifecycle. ---

    @Bean
    @Primary
    public com.dvarahq.gateway.core.a2a.A2aTaskService licensedA2aTaskService(
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.core.audit.AuditWriter> sharedAuditWriter,
            ApiKeyRepository apiKeyRepository,
            A2aAgentRepository agentRepository,
            SecretProvider secretProvider,
            A2aPolicyEngine policyEngine,
            PiiEnforcer piiEnforcer,
            A2aAuditWriter auditWriter,
            A2aHopRepository hopRepository,
            RestClient a2aUpstreamRestClient,
            com.dvarahq.a2a.core.streaming.A2aStreamingProperties streamingProperties,
            com.dvarahq.core.enforcement.StreamingEnforcementEngine streamingEngine,
            com.dvarahq.core.enforcement.StreamingPostureProvider postureProvider,
            com.dvarahq.core.audit.AuditWriter enforcementAuditWriter,
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.core.enforcement.StreamingEnforcementTelemetry> streamingTelemetry,
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver> ownedCredentials,
            com.dvarahq.a2a.core.A2aDoorwayControls doorwayControls,
            org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterRegistry,
            com.dvarahq.a2a.core.tasks.A2aTaskLifecycle taskLifecycle,
            com.dvarahq.a2a.core.streaming.A2aStreamCarry streamCarry,
            com.dvarahq.a2a.core.streaming.A2aTaskStreamLedger taskLedger,
            com.dvarahq.gateway.core.a2a.A2aEndpointTransport a2aEndpointTransport,
            com.dvarahq.a2a.core.push.A2aPushConfigs a2aPushConfigs,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.session.SessionKillIndex> killIndex,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.session.SessionKillEnforcement> killEnforcement,
            com.dvarahq.gateway.core.net.ResponseLimitResolver a2aResponseLimitResolver,
            com.dvarahq.a2a.core.tls.A2aPeerTls a2aPeerTls,
            A2aPeerProtocols a2aPeerProtocols,
            com.dvarahq.a2a.core.extension.A2aExtensionGovernor a2aExtensionGovernor,
            A2aHopTracing a2aHopTracing,
            com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationCheck a2aVerifiedDelegationCheck,
            com.dvarahq.a2a.core.governance.A2aCallerAccess a2aCallerAccess,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth> upstreamOAuth,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.a2a.core.upstream.A2aUpstreamSigV4> upstreamSigV4,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.a2a.core.upstream.A2aClientCertificates> clientCertificates,
            com.dvarahq.a2a.core.routing.A2aRuntimeRouter a2aRuntimeRouter) {
        var unaryConnector = new com.dvarahq.a2a.core.upstream.A2aUpstreamConnector(a2aUpstreamRestClient,
                a2aEndpointTransport, a2aResponseLimitResolver);
        unaryConnector.setPeerTls(a2aPeerTls,
                java.time.Duration.ofSeconds(streamingProperties.getConnectTimeoutSeconds()),
                java.time.Duration.ofSeconds(streamingProperties.getReadTimeoutSeconds()));
        unaryConnector.setTracing(a2aHopTracing);
        unaryConnector.setRouter(a2aRuntimeRouter);
        var streamConnector = new com.dvarahq.a2a.core.streaming.A2aStreamingConnector(streamingProperties,
                a2aEndpointTransport, a2aResponseLimitResolver);
        streamConnector.setPeerTls(a2aPeerTls);
        streamConnector.setTracing(a2aHopTracing);
        var service = new com.dvarahq.a2a.core.tasks.DefaultA2aTaskService(
                callers(apiKeyRepository, sharedAuditWriter.getIfAvailable()), agentRepository, secretProvider,
                policyEngine, piiEnforcer, auditWriter, hopRepository,
                unaryConnector,
                streamConnector,
                streamingProperties, streamingEngine, postureProvider, enforcementAuditWriter,
                streamingTelemetry.getIfAvailable(() ->
                        com.dvarahq.core.enforcement.StreamingEnforcementTelemetry.NOOP));
        service.setOwnedCredentials(ownedCredentials.getIfAvailable());
        service.setUpstreamOAuth(upstreamOAuth.getIfAvailable());
        service.setUpstreamSigV4(upstreamSigV4.getIfAvailable());
        service.setClientCertificates(clientCertificates.getIfAvailable());
        service.setDoorwayControls(doorwayControls);
        service.setMeterRegistry(meterRegistry.getIfAvailable());         // Q3-03-8
        service.setTaskLifecycle(taskLifecycle);
        service.setStreamCarry(streamCarry);
        service.setTransport(a2aEndpointTransport);
        service.setPushConfigs(a2aPushConfigs);
        service.setTaskLedger(taskLedger);
        service.setKillIndex(killIndex.getIfAvailable(), killEnforcement.getIfAvailable());
        service.setPeerProtocols(a2aPeerProtocols);
        service.setRouter(a2aRuntimeRouter);
        service.setExtensions(a2aExtensionGovernor);
        service.setVerifiedDelegation(a2aVerifiedDelegationCheck);
        service.setCallerAccess(a2aCallerAccess);
        return service;
    }

    /**
     * The task lifecycle every A2A doorway holds a peer to: terminal states are final, and an
     * auth-required state is policed per workspace ({@code a2a.auth-required}).
     */
    @Bean
    public com.dvarahq.a2a.core.tasks.A2aTaskLifecycle a2aTaskLifecycle(A2aAuditWriter auditWriter,
            WorkspaceRepository workspaceRepository,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.mcp.LoopDetector> loopDetector,
            org.springframework.beans.factory.ObjectProvider<A2aSessionTracker> sessionTracker,
            @org.springframework.beans.factory.annotation.Qualifier("a2aUpstreamConnector")
            org.springframework.beans.factory.ObjectProvider<A2aFilter> upstreamConnector) {
        var lifecycle = new com.dvarahq.a2a.core.tasks.A2aTaskLifecycle(auditWriter, workspaceRepository);
        // The same task created again and again is a loop, judged by the detector the MCP plane's task
        // creations are. The connector is looked up when a task must be cancelled, not now.
        if (loopDetector.getIfAvailable() instanceof com.dvarahq.gateway.core.a2a.A2aTaskCreationCheck check) {
            lifecycle.setCreationCheck(check, sessionTracker.getIfAvailable(), upstreamConnector::getIfAvailable);
        }
        return lifecycle;
    }

    @Bean
    public A2aFilter a2aTaskStateFilter(com.dvarahq.a2a.core.tasks.A2aTaskLifecycle taskLifecycle) {
        return new com.dvarahq.a2a.core.filter.A2aTaskStateFilter(taskLifecycle);
    }

    // --- Filters (ordered by A2aFilter.order()). ---

    /**
     * The A2A plane's response limits: {@code a2a.response-limits.*}, with each workspace's own
     * ({@code a2a.response-limits.*} in its metadata) laid over them.
     */
    @Bean
    public com.dvarahq.gateway.core.net.ResponseLimitResolver a2aResponseLimitResolver(
            A2aResponseLimitsProperties responseLimits,
            org.springframework.beans.factory.ObjectProvider<WorkspaceRepository> workspaces) {
        return new com.dvarahq.gateway.core.net.ResponseLimitResolver(responseLimits.toLimits(),
                workspaces.getIfAvailable(), com.dvarahq.gateway.core.net.ResponseLimits.A2A_KEY_PREFIX);
    }

    /**
     * W3C Trace Context on every hop: a span per hop, and its context sent to the peer. With no tracer on the
     * classpath (or a no-op one), hops are sent as before.
     */
    @Bean
    public A2aHopTracing a2aHopTracing(
            org.springframework.beans.factory.ObjectProvider<io.micrometer.tracing.Tracer> tracer,
            org.springframework.beans.factory.ObjectProvider<io.micrometer.tracing.propagation.Propagator> propagator) {
        return new A2aHopTracing(tracer.getIfAvailable(), propagator.getIfAvailable());
    }

    /** Shared RestClient for outbound hops to peer agents. */
    @Bean
    public RestClient a2aUpstreamRestClient(com.dvarahq.a2a.core.streaming.A2aStreamingProperties streaming,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.net.RegisteredUpstreamEgress> egress) {
        // Peer URLs are caller-supplied. RestClient.create() happened not to follow a POST
        // redirect; stating it keeps a later change of default from reopening the hole.
        // And it had no connect or read timeout, so a stalled peer held message:send indefinitely. The
        // streaming plane's timeouts apply.
        // And the address connected to is checked. (Hops go through a2aPeerTls, which does the same.)
        return RestClient.builder()
                .requestFactory(upstreamEgress(egress).http()
                        .connectTimeout(java.time.Duration.ofSeconds(streaming.getConnectTimeoutSeconds()))
                        .readTimeout(java.time.Duration.ofSeconds(streaming.getReadTimeoutSeconds()))
                        .build().requestFactory())
                .build();
    }

    @Bean
    public A2aFilter a2aAuthFilter(ApiKeyRepository apiKeyRepository,
                                   WorkspaceRepository workspaceRepository,
                                   org.springframework.beans.factory.ObjectProvider<
                                           com.dvarahq.core.audit.AuditWriter> auditWriter,
                                   org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.a2a.A2aBusinessTasks> businessTasks,
                                   org.springframework.beans.factory.ObjectProvider<
                                           com.dvarahq.gateway.core.auth.UserTokenVerifier> userTokens) {
        A2aAuthFilter filter = new A2aAuthFilter(apiKeyRepository, workspaceRepository);
        filter.setAuditWriter(auditWriter.getIfAvailable());
        filter.setBusinessTasks(businessTasks.getIfAvailable());
        filter.setServiceTokens(serviceTokens());   // C-AUTH A1, A4
        filter.setUserTokens(userTokens.getIfAvailable());   // A signed-in user as the caller
        return filter;
    }

    @Bean
    public A2aFilter a2aRegistryFilter(A2aAgentRepository agentRepository, SecretProvider secretProvider,
                                       org.springframework.beans.factory.ObjectProvider<
                                               com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver> ownedCredentials,
                                       A2aPeerProtocols a2aPeerProtocols,
                                       org.springframework.beans.factory.ObjectProvider<
                                               com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth> upstreamOAuth,
                                       org.springframework.beans.factory.ObjectProvider<
                                               com.dvarahq.a2a.core.upstream.A2aUpstreamSigV4> upstreamSigV4,
                                       org.springframework.beans.factory.ObjectProvider<
                                               com.dvarahq.a2a.core.upstream.A2aClientCertificates> clientCertificates,
                                       com.dvarahq.a2a.core.routing.A2aRuntimeRouter a2aRuntimeRouter) {
        A2aRegistryFilter filter = new A2aRegistryFilter(agentRepository, secretProvider);
        filter.setRouter(a2aRuntimeRouter);
        filter.setOwnedCredentials(ownedCredentials.getIfAvailable());
        filter.setUpstreamOAuth(upstreamOAuth.getIfAvailable());
        filter.setUpstreamSigV4(upstreamSigV4.getIfAvailable());
        filter.setClientCertificates(clientCertificates.getIfAvailable());
        filter.setPeerProtocols(a2aPeerProtocols);
        filter.setDeferCredentials(true);   // The credential filter at 437 resolves it, after the caller check
        return filter;
    }

    /** Order 437: the peer credential, after the caller check at 435. */
    @Bean
    public A2aFilter a2aCredentialFilter(
            @org.springframework.beans.factory.annotation.Qualifier("a2aRegistryFilter") A2aFilter registry) {
        return new com.dvarahq.a2a.core.filter.A2aCredentialFilter((A2aRegistryFilter) registry);
    }

    /**
     * Reads and checks the client certificate of each mutual-TLS agent, for every place a hop is sent, and
     * records a refusal. One per process, so a certificate is parsed once per credential value. A hop to an
     * AgentRun runtime the bundle names presents the gateway's enrolment certificate, when the gateway has one.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public com.dvarahq.a2a.core.upstream.A2aClientCertificates a2aClientCertificates(
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.core.audit.AuditWriter> auditWriter,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.net.GatewayClientIdentity>
                    gatewayIdentity) {
        // Hops to an AgentRun runtime the bundle names present the gateway's enrolment certificate
        com.dvarahq.gateway.core.net.GatewayClientIdentity identity = () -> {
            var current = gatewayIdentity.getIfAvailable();
            return current == null ? null : current.current();
        };
        return new com.dvarahq.a2a.core.upstream.A2aClientCertificates(auditWriter.getIfAvailable(),
                java.time.Clock.systemUTC(), identity);
    }

    /**
     * The signer of hops to AWS_SIGV4 agents, for every place a hop resolves its credential, with the process's
     * one view of the gateway's own AWS identity and of each host's clock skew.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public com.dvarahq.a2a.core.upstream.A2aUpstreamSigV4 a2aUpstreamSigV4(
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.aws.AwsGatewayCredentials> gateway,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.aws.AwsClockSkew> clock,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.core.audit.AuditWriter> auditWriter) {
        return new com.dvarahq.a2a.core.upstream.A2aUpstreamSigV4(gateway.getIfAvailable(), clock.getIfAvailable(),
                auditWriter.getIfAvailable());
    }

    /**
     * The peer credential of an agent that obtains it with OAuth client credentials, for every place a hop
     * resolves one. Uses the process's one token client, so the MCP and A2A planes keep one set of tokens.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth a2aUpstreamOAuth(
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.gateway.core.oauth.UpstreamOAuthTokenClient> tokenClient,
            SecretProvider secretProvider,
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver> ownedCredentials,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.core.audit.AuditWriter> auditWriter) {
        return new com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth(tokenClient.getIfAvailable(), secretProvider,
                ownedCredentials.getIfAvailable(), auditWriter.getIfAvailable());
    }

    /** Refuses a hop to a peer that offers no interface the gateway can use. */
    @Bean
    public A2aFilter a2aPeerProtocolFilter() {
        return new com.dvarahq.a2a.core.filter.A2aPeerProtocolFilter();
    }

    @Bean
    public A2aFilter a2aPolicyFilter(A2aPolicyEngine policyEngine) {
        return new A2aPolicyFilter(policyEngine);
    }

    @Bean
    public A2aFilter a2aAuditFilter(A2aAuditWriter auditWriter, A2aHopRepository hopRepository,
            org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterRegistry) {
        A2aAuditFilter filter = new A2aAuditFilter(auditWriter, hopRepository);
        filter.setMeterRegistry(meterRegistry.getIfAvailable());   // Q3-03-8
        return filter;
    }

    /**
     * On a pod with no database the audit writer above is the no-op, and every A2A audit event is
     * dropped. This says so at startup and on {@code /actuator/gateway-status}.
     */
    @Bean
    public A2aAuditPostureCheck a2aAuditPostureCheck(A2aAuditWriter auditWriter) {
        return new A2aAuditPostureCheck(auditWriter);
    }

    /** Refuses an oversized message before it is scanned; order 440. */
    @Bean
    public A2aFilter a2aMessageSizeFilter(A2aLimitsProperties limits) {
        return new com.dvarahq.a2a.core.filter.A2aMessageSizeFilter(limits.getMaxMessageLength());
    }

    @Bean
    public A2aFilter a2aPiiFilter(PiiEnforcer piiEnforcer, A2aAuditWriter auditWriter) {
        return new A2aPiiFilter(piiEnforcer, auditWriter);
    }

    /**
     * A peer's reply is scanned for prompt injection with the MCP plane's detector; order 505. Taken through a
     * provider, not a condition: a condition on the detector bean is decided before the open core defines it, and the
     * scan would be left out with nothing said (A2aInjectionFilterWiringTest).
     */
    @Bean
    public A2aFilter a2aInjectionFilter(org.springframework.beans.factory.ObjectProvider<
                                                com.dvarahq.core.guardrail.GuardrailDetector> detector,
                                        com.dvarahq.core.workspace.WorkspaceRepository workspaces,
                                        A2aAuditWriter auditWriter,
                                        org.springframework.beans.factory.ObjectProvider<
                                                com.dvarahq.core.workspace.settings.GuardrailSettingsRepository> settings) {
        var filter = new com.dvarahq.a2a.core.filter.A2aInjectionFilter(detector.getIfAvailable(), workspaces,
                auditWriter);
        filter.setGuardrailSettings(settings.getIfAvailable());
        return filter;
    }

    // --- The signed delegation chain. ---

    /**
     * The key delegation chains are signed with: {@code dvara.a2a.delegation.signing-secret}, else derived from the
     * audit HMAC secret, so every pod agrees with no new setup. With neither, the guard runs as {@code off}, and the
     * gateway says so once at startup.
     */
    @Bean
    public com.dvarahq.a2a.core.delegation.A2aDelegationSigner a2aDelegationSigner(
            @org.springframework.beans.factory.annotation.Value("${dvara.a2a.delegation.signing-secret:}") String signingSecret,
            @org.springframework.beans.factory.annotation.Value("${dvara.audit.hmac-secret:}") String auditSecret,
            org.springframework.core.env.Environment environment,
            com.dvarahq.a2a.core.delegation.A2aDelegationProperties properties) {
        // Throws on a production-class profile when the secret is a placeholder or too short; or
        // missing while the fleet asks the guard to run.
        var signer = com.dvarahq.a2a.core.delegation.A2aDelegationSigner.forStartup(signingSecret, auditSecret,
                environment.getActiveProfiles(), properties.defaults().mode());
        var log = org.slf4j.LoggerFactory.getLogger(A2aGatewayAutoConfiguration.class);
        if (signer.keySource() == com.dvarahq.a2a.core.delegation.A2aDelegationSigner.KeySource.REFUSED) {
            log.warn("A2A delegation chains cannot be signed: {}. On this dev profile the delegation guard runs as "
                    + "off: no chain is checked or forwarded. A production-class profile refuses to start.",
                    signer.refusal());
        } else if (!signer.available()) {
            log.error("A2A delegation chains cannot be signed: neither dvara.a2a.delegation.signing-secret "
                    + "(DVARA_A2A_DELEGATION_SIGNING_SECRET) nor dvara.audit.hmac-secret is set. The delegation guard "
                    + "runs as off: no chain is checked or forwarded.");
        } else {
            log.info("A2A delegation chains are signed with the {} key", signer.keySource() ==
                    com.dvarahq.a2a.core.delegation.A2aDelegationSigner.KeySource.CONFIGURED
                    ? "configured (dvara.a2a.delegation.signing-secret)" : "audit-derived");
        }
        return signer;
    }

    /**
     * Whether this pod can run the guard, on gateway-status and as a gauge. And where the session hop
     * budget is counted.
     */
    @Bean
    public com.dvarahq.a2a.core.delegation.A2aDelegationGuardStatus a2aDelegationGuardStatus(
            com.dvarahq.a2a.core.delegation.A2aDelegationSigner signer,
            com.dvarahq.a2a.core.delegation.A2aDelegationProperties properties,
            org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterRegistry,
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.gateway.core.session.SessionHopBudgetStore> hopBudgets) {
        var status = new com.dvarahq.a2a.core.delegation.A2aDelegationGuardStatus(signer, properties,
                meterRegistry.getIfAvailable());
        status.setHopBudgetStore(hopBudgets.getIfAvailable());
        return status;
    }

    /**
     * A minimum cluster size above 1 asks for a count shared by the fleet. A gateway with only its own memory
     * cannot give one, so it does not start rather than count alone.
     */
    public static void requireSharedHopBudget(com.dvarahq.a2a.core.delegation.A2aDelegationProperties properties,
                                       com.dvarahq.gateway.core.session.SessionHopBudgetStore store) {
        if (properties.getHopBudgetMinClusterSize() > 1 && (store == null || !store.shared())) {
            throw new IllegalStateException("a2a.delegation.hop-budget-min-cluster-size is "
                    + properties.getHopBudgetMinClusterSize() + ", but this gateway has no cluster to count "
                    + "session hops in, so it could only count its own. Run the gateway with its cluster, or set "
                    + "a2a.delegation.hop-budget-min-cluster-size to 0.");
        }
    }

    @Bean
    public com.dvarahq.a2a.core.delegation.A2aDelegation a2aDelegation(
            com.dvarahq.a2a.core.delegation.A2aDelegationSigner signer,
            com.dvarahq.a2a.core.delegation.A2aDelegationProperties properties,
            A2aAuditWriter auditWriter,
            A2aAgentRepository agentRepository,
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.gateway.core.a2a.A2aApiKeyBindingRepository> apiKeyBindings,
            WorkspaceRepository workspaceRepository,
            org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterRegistry,
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.gateway.core.session.SessionHopBudgetStore> hopBudgets) {
        var delegation = new com.dvarahq.a2a.core.delegation.A2aDelegation(signer, properties, auditWriter);
        delegation.setMeterRegistry(meterRegistry.getIfAvailable());
        // Each session's hop count: the gateways' cluster, else this pod's memory.
        var hopBudgetStore = hopBudgets.getIfAvailable(
                com.dvarahq.gateway.core.session.InMemorySessionHopBudgetStore::new);
        requireSharedHopBudget(properties, hopBudgetStore);
        delegation.setHopBudgetStore(hopBudgetStore);
        // A workspace's a2a.delegation.* over the fleet defaults, read through the workspace repository: the
        // database, or the bundle, so a change reaches a running gateway with the next bundle it applies.
        delegation.setWorkspaceSettings(workspaceId -> workspaceRepository.findById(workspaceId)
                .map(w -> com.dvarahq.gateway.core.a2a.A2aDelegationSettings.over(
                        w.governanceSettings(), properties.defaults()))
                .orElse(null));
        // The agent an API key acts as: a database, the bundle, or none.
        delegation.setCallerAgents(new com.dvarahq.a2a.core.delegation.A2aCallerAgents(
                apiKeyBindings.getIfAvailable(() -> com.dvarahq.gateway.core.a2a.A2aApiKeyBindingRepository.NONE),
                agentRepository));
        return delegation;
    }

    /** Order 415: verifies the chain a hop arrived with. */
    @Bean
    public A2aFilter a2aDelegationChainFilter(com.dvarahq.a2a.core.delegation.A2aDelegation delegation) {
        return new com.dvarahq.a2a.core.filter.A2aDelegationChainFilter(delegation);
    }

    /**
     * Checks a verifiable delegation chain ({@code DvaraDeleg}) against the registry's pinned agent keys,
     * for the filter at 430 and the streaming and task services. Every outcome is written on the A2A
     * plane's own audit chain ({@code A2A_DELEGATION_VERIFIED}, {@code _RECORDED}, {@code _INVALID}).
     */
    @Bean
    public com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationCheck a2aVerifiedDelegationCheck(
            A2aAgentRepository agentRepository,
            com.dvarahq.a2a.core.delegation.A2aDelegationProperties properties,
            A2aAuditWriter auditWriter,
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.gateway.core.a2a.A2aApiKeyBindingRepository> apiKeyBindings,
            WorkspaceRepository workspaceRepository,
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.a2a.core.delegation.A2aDelegationRevocations> revocations) {
        var check = new com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationCheck(
                new com.dvarahq.a2a.core.delegation.verify.RegistryDelegationKeyResolver(agentRepository),
                agentRepository, properties);
        check.setCallerAgents(new com.dvarahq.a2a.core.delegation.A2aCallerAgents(
                apiKeyBindings.getIfAvailable(() -> com.dvarahq.gateway.core.a2a.A2aApiKeyBindingRepository.NONE),
                agentRepository));
        check.setListener(new com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationAudit(auditWriter));
        // Blocks and issuers withdrawn on the revocation deny-list;
        // none on a gateway with no control plane.
        check.setRevocations(revocations.getIfAvailable(
                () -> com.dvarahq.a2a.core.delegation.A2aDelegationRevocations.NONE));
        // A workspace's lifetime ceiling and require-verified, from
        // the database or the bundle.
        check.setWorkspaceSettings(workspaceId -> workspaceRepository.findById(workspaceId)
                .map(w -> com.dvarahq.gateway.core.a2a.A2aVerifiedDelegationSettings.over(w.governanceSettings()))
                .orElse(com.dvarahq.gateway.core.a2a.A2aVerifiedDelegationSettings.NONE));
        return check;
    }

    /** Who may use the target agent, and the verified user for policy; one instance for every doorway. */
    @Bean
    public com.dvarahq.a2a.core.governance.A2aCallerAccess a2aCallerAccess(
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.auth.UserTokenVerifier> verifier,
            A2aAuditWriter auditWriter,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.a2a.A2aAgentRepository> agents,
            org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meters,
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.a2a.core.governance.A2aAgentCalls.FieldCheck> fieldCheck) {
        var access = new com.dvarahq.a2a.core.governance.A2aCallerAccess(verifier.getIfAvailable(), auditWriter);
        // The agent-call field. The check is the paid build's (a2a-gateway-paid, over the control plane's CA and
        // the enrolled runtimes); with none, every field is refused (no_trust_anchor), as on a gateway not enrolled.
        var calls = new com.dvarahq.a2a.core.governance.A2aAgentCalls(fieldCheck.getIfAvailable(), auditWriter,
                meters.getIfAvailable());
        // An agents entry admits an agent call only when the bundle maps that agent to the signing runtime, through the
        // agent's serving runtimes only: the enrolled-runtimes list says who may sign, not which agent it runs.
        calls.setAgentRuntimes((workspaceId, agentId, runtimeId) -> {
            var repository = agents.getIfAvailable();
            if (repository == null) {
                return false;
            }
            for (var entry : repository.findByWorkspaceId(workspaceId)) {
                if (agentId.equals(entry.getAgentId()) && entry.getServingRuntimes() != null
                        && entry.getServingRuntimes().stream().anyMatch(r -> runtimeId.equals(r.runtimeId()))) {
                    return true;
                }
            }
            return false;
        });
        access.setAgentCalls(calls);
        return access;
    }

    /** Order 435: refuses a caller not on the target agent's allowed users. */
    @Bean
    public A2aFilter a2aCallerAccessFilter(com.dvarahq.a2a.core.governance.A2aCallerAccess access) {
        return new com.dvarahq.a2a.core.filter.A2aCallerAccessFilter(access);
    }

    /** Order 430: verifies the caller's verifiable chain and stamps its grants, before policy. */
    @Bean
    public A2aFilter a2aVerifiedDelegationFilter(
            com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationCheck check) {
        return new com.dvarahq.a2a.core.filter.A2aVerifiedDelegationFilter(check);
    }

    /** Order 520: forwards the chain with this hop appended. */
    @Bean
    public A2aFilter a2aDelegationFilter(com.dvarahq.a2a.core.delegation.A2aDelegation delegation) {
        return new com.dvarahq.a2a.core.filter.A2aDelegationFilter(delegation);
    }

    /** Order 560: the session's safety hop budget; a place is given back when the hop is not forwarded. */
    @Bean
    public A2aFilter a2aSessionHopBudgetFilter(com.dvarahq.a2a.core.delegation.A2aDelegation delegation) {
        return new com.dvarahq.a2a.core.filter.A2aSessionHopBudgetFilter(delegation);
    }

    @Bean
    public A2aFilter a2aLoopDetectionFilter(A2aLoopDetector loopDetector, A2aSessionTracker sessionTracker,
                                            A2aAuditWriter auditWriter) {
        return new A2aLoopDetectionFilter(loopDetector, sessionTracker, auditWriter);
    }
    /**
     * The hop cap's place in the chain (550) and at the doorways that do not run it. With no paid add-on there is no
     * cap: hops pass. The paid gateway add-on registers its {@code A2aCapFilter} under this name first.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean(name = "a2aCapFilter")
    public A2aFilter a2aCapFilter() {
        return new A2aFilter() {
            @Override
            public com.dvarahq.gateway.core.a2a.A2aResponse filter(
                    com.dvarahq.gateway.core.a2a.A2aRequest request, com.dvarahq.gateway.core.a2a.A2aFilterChain chain) {
                return chain.doFilter(request);
            }

            @Override
            public int order() {
                return 550;
            }
        };
    }

    /**
     * The chain's auth, cap and approval filters, for the doorways that do not run the chain
     * ({@code message:stream}, the task and push-config operations, Agent Card discovery). The same
     * instances, so a change to a filter reaches every doorway.
     */
    @Bean
    public com.dvarahq.a2a.core.A2aDoorwayControls a2aDoorwayControls(
            @org.springframework.beans.factory.annotation.Qualifier("a2aAuthFilter") A2aFilter authFilter,
            @org.springframework.beans.factory.annotation.Qualifier("a2aCapFilter") A2aFilter capFilter,
            @org.springframework.beans.factory.annotation.Qualifier("a2aApprovalFilter")
            org.springframework.beans.factory.ObjectProvider<A2aFilter> approvalFilter) {
        // The approval filter is the paid build's (a2a-gateway-paid); with none, no hop waits for a reviewer.
        return new com.dvarahq.a2a.core.A2aDoorwayControls(authFilter, capFilter, approvalFilter.getIfAvailable());
    }

    @Bean
    public A2aFilter a2aSessionRecordingFilter(A2aSessionTracker sessionTracker) {
        return new A2aSessionRecordingFilter(sessionTracker);
    }

    /** Refuses a killed session at 420, before the cap (550) and approval (600) count or park the hop. */
    @Bean
    public A2aFilter a2aSessionKillFilter(A2aSessionTracker sessionTracker,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.session.SessionKillIndex> killIndex,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.session.SessionKillEnforcement> enforcement) {
        // Also refuses a session killed on the LLM or MCP plane, and records the first refusal.
        return new com.dvarahq.a2a.core.filter.A2aSessionKillFilter(sessionTracker, killIndex.getIfAvailable(),
                enforcement.getIfAvailable());
    }

    @Bean
    public A2aFilter a2aUpstreamConnector(RestClient a2aUpstreamRestClient,
                                          com.dvarahq.gateway.core.a2a.A2aEndpointTransport a2aEndpointTransport,
                                          com.dvarahq.gateway.core.net.ResponseLimitResolver a2aResponseLimitResolver,
                                          com.dvarahq.a2a.core.streaming.A2aStreamingProperties streaming,
                                          com.dvarahq.a2a.core.tls.A2aPeerTls a2aPeerTls,
                                          A2aHopTracing a2aHopTracing,
                                          com.dvarahq.a2a.core.runtime.A2aRuntimes a2aRuntimes,
                                          com.dvarahq.a2a.core.routing.A2aRuntimeRouter a2aRuntimeRouter) {
        var connector = new A2aUpstreamConnector(a2aUpstreamRestClient, a2aEndpointTransport, a2aResponseLimitResolver);
        connector.setRouter(a2aRuntimeRouter);
        connector.setTracing(a2aHopTracing);
        connector.setRuntimes(a2aRuntimes);
        connector.setPeerTls(a2aPeerTls,
                java.time.Duration.ofSeconds(streaming.getConnectTimeoutSeconds()),
                java.time.Duration.ofSeconds(streaming.getReadTimeoutSeconds()));
        return connector;
    }

    /**
     * The agent runtimes the plane can front (LangGraph). Off unless {@code a2a.runtimes.enabled} is true: a hop
     * to a runtime agent is then refused with {@code A2A_RUNTIME_DISABLED}, and nothing is sent to it.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public com.dvarahq.a2a.core.runtime.A2aRuntimes a2aRuntimes(com.dvarahq.a2a.core.runtime.A2aRuntimeProperties properties) {
        if (properties.isEnabled()) {
            org.slf4j.LoggerFactory.getLogger(A2aGatewayAutoConfiguration.class).info(
                    "A2A runtimes are on (a2a.runtimes.enabled): agents registered with a runtime are called through "
                            + "its adapter (LANGGRAPH), under the same governance as A2A peers.");
        }
        return com.dvarahq.a2a.core.runtime.A2aRuntimes.standard(properties.isEnabled());
    }

    /**
     * A2A requires HTTPS: no hop, stream, Agent Card fetch or push callback goes to an http:// URL.
     * {@code dvara.a2a.allow-plaintext-endpoints=true} allows http:// on a development profile only; on any other
     * profile it is ignored, and this says so once at startup.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public com.dvarahq.gateway.core.a2a.A2aEndpointTransport a2aEndpointTransport(
            @org.springframework.beans.factory.annotation.Value("${dvara.a2a.allow-plaintext-endpoints:false}")
            boolean allowPlaintext,
            org.springframework.core.env.Environment environment) {
        var transport = com.dvarahq.gateway.core.a2a.A2aEndpointTransport.forStartup(allowPlaintext, environment.getActiveProfiles());
        var log = org.slf4j.LoggerFactory.getLogger(A2aGatewayAutoConfiguration.class);
        if (transport.requestIgnored()) {
            log.warn("dvara.a2a.allow-plaintext-endpoints=true is ignored: it works only on a development profile {}, "
                    + "and the active profiles are {}. A2A peers are reached over https:// only.",
                    com.dvarahq.gateway.core.a2a.A2aEndpointTransport.DEV_PROFILES, java.util.List.of(environment.getActiveProfiles()));
        } else if (transport.allowsPlaintext()) {
            log.warn("dvara.a2a.allow-plaintext-endpoints=true on a development profile: A2A peers and push callbacks "
                    + "may be http://, and a hop to one sends its credentials in clear text. Never use this in production.");
        }
        return transport;
    }
}
