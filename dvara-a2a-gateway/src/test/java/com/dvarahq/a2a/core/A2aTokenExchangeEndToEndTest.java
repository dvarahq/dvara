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
import com.dvarahq.a2a.core.filter.A2aRegistryFilter;
import com.dvarahq.a2a.core.streaming.A2aStreamingConnector;
import com.dvarahq.a2a.core.streaming.A2aStreamingProperties;
import com.dvarahq.a2a.core.streaming.DefaultA2aStreamingService;
import com.dvarahq.a2a.core.tasks.DefaultA2aTaskService;
import com.dvarahq.a2a.core.upstream.A2aUpstreamConnector;
import com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth;
import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.credential.CredentialFingerprint;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aAuthScheme;
import com.dvarahq.gateway.core.a2a.A2aEndpointTransport;
import com.dvarahq.gateway.core.a2a.A2aHopRecord;
import com.dvarahq.gateway.core.a2a.A2aHopRepository;
import com.dvarahq.gateway.core.a2a.A2aLoopDetectionResult;
import com.dvarahq.gateway.core.a2a.A2aLoopDetector;
import com.dvarahq.gateway.core.a2a.A2aOAuthFlow;
import com.dvarahq.gateway.core.a2a.A2aPolicyDecision;
import com.dvarahq.gateway.core.a2a.A2aPolicyEngine;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aSessionTracker;
import com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import com.dvarahq.gateway.core.oauth.StubTokenEndpoint;
import com.dvarahq.gateway.core.oauth.UpstreamOAuth;
import com.dvarahq.gateway.core.oauth.UpstreamOAuthTokenClient;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A DELEGATED A2A agent that exchanges the caller's token (RFC 8693), end to end on every hop path: the send
 * chain, streaming and task calls, against a local token endpoint that checks the RFC 8693 form and a real local peer.
 * The peer sees only the exchanged token, never the caller's; one caller's exchanged token is never sent for another;
 * a refused exchange sends nothing; and the caller's own DVARA API key in the delegated header is refused (G1).
 */
class A2aTokenExchangeEndToEndTest {

    private static final String WORKSPACE = "t1";
    private static final String REF = "researcher-client-secret";

    private static final PiiEnforcer PASS_THROUGH = new PiiEnforcer() {
        @Override public ChatRequest enforceRequest(ChatRequest r, String t) { return r; }
        @Override public ChatResponse enforceResponse(ChatResponse r, String t) { return r; }
        @Override public ChatRequest stripForCache(ChatRequest r, String t) { return r; }
        @Override public String enforceBlob(String content, String workspaceId) { return content; }
    };

    private HttpServer peer;
    /** The credential the peer received on each request, in order: the X-API-Key header, or "-" when none came. */
    private final List<String> received = new CopyOnWriteArrayList<>();
    /** The workspace's credential store: rotating a credential replaces the secret under the same reference. */
    private final Map<String, String> owned = new ConcurrentHashMap<>();

    private final A2aAgentRepository agents = mock(A2aAgentRepository.class);
    private final A2aHopRepository hops = mock(A2aHopRepository.class);
    private final A2aAuditWriter audit = mock(A2aAuditWriter.class);
    private final A2aCallerAuthenticator authenticator = mock(A2aCallerAuthenticator.class);
    private final A2aPolicyEngine policy = mock(A2aPolicyEngine.class);

    private A2aAuthMode authMode = A2aAuthMode.DELEGATED;
    /** No stored credential: the agent exchanges the caller's token. */
    private String credentialRef = null;
    /** False: the agent exchanges; true: it passes the caller's token through (and has no OAuth setting). */
    private boolean passthrough = false;
    private static final String CALLER_TOKEN = "caller-obo-token-MARKER";
    private String peerVersion = "0.3";

    private final StubTokenEndpoint tokenEndpoint;
    private final AuditWriter refusals = mock(AuditWriter.class);
    private volatile Instant now = Instant.parse("2026-10-09T12:00:00Z");
    private final UpstreamOAuthTokenClient tokens = new UpstreamOAuthTokenClient(
            RegisteredUpstreamEgress.loopbackAllowedForTests(), Duration.ofSeconds(2), Duration.ofSeconds(5),
            Duration.ofSeconds(30), new Clock() {
                @Override public ZoneId getZone() { return ZoneOffset.UTC; }
                @Override public Clock withZone(ZoneId zone) { return this; }
                @Override public Instant instant() { return now; }
            });

    A2aTokenExchangeEndToEndTest() throws Exception {
        tokenEndpoint = new StubTokenEndpoint();
    }

    private A2aUpstreamOAuth upstreamOAuth() {
        return new A2aUpstreamOAuth(tokens, mock(SecretProvider.class), ownedCredentials(), refusals);
    }

    @BeforeEach
    void startPeer() throws Exception {
        owned.put(REF, "client-s3cr3t");
        peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        peer.createContext("/a2a", exchange -> {
            String key = exchange.getRequestHeaders().getFirst("X-API-Key");
            String bearer = exchange.getRequestHeaders().getFirst("Authorization");
            received.add(key != null ? key : bearer != null ? bearer : "-");
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean v1 = "1.0".equals(peerVersion);
            boolean stream = body.contains("\"method\":\"message/stream\"")
                    || body.contains("\"method\":\"tasks/resubscribe\"")
                    || body.contains("\"method\":\"SendStreamingMessage\"")
                    || body.contains("\"method\":\"SubscribeToTask\"");
            String message = v1
                    ? "{\"message\":{\"messageId\":\"r1\",\"role\":\"ROLE_AGENT\",\"parts\":[{\"text\":\"ok\"}]}}"
                    : "{\"kind\":\"message\",\"messageId\":\"r1\",\"role\":\"agent\",\"parts\":[{\"kind\":\"text\",\"text\":\"ok\"}]}";
            String task = v1
                    ? "{\"id\":\"task-1\",\"contextId\":\"ctx-1\",\"status\":{\"state\":\"TASK_STATE_COMPLETED\"}}"
                    : "{\"id\":\"task-1\",\"contextId\":\"ctx-1\",\"kind\":\"task\",\"status\":{\"state\":\"completed\"}}";
            boolean send = body.contains("\"method\":\"message/") || body.contains("\"method\":\"SendMessage\"")
                    || body.contains("\"method\":\"SendStreamingMessage\"");
            String result = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":" + (send ? message : task) + "}";
            byte[] reply;
            if (stream) {
                reply = ("data: " + result + "\n\n").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            } else {
                reply = result.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
            }
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        peer.start();

        when(agents.findByAgentIdAndWorkspaceId("researcher", WORKSPACE)).thenAnswer(inv -> Optional.of(
                A2aAgent.builder().id("row-1").agentId("researcher").workspaceId(WORKSPACE)
                        .endpointUrl(endpoint()).authScheme(A2aAuthScheme.HTTP).authMode(authMode)
                        .credentialRef(credentialRef).delegatedPassthrough(passthrough)
                        .upstreamOAuth(passthrough ? null : UpstreamOAuth.builder()
                                .grant(UpstreamOAuth.TOKEN_EXCHANGE).tokenUrl(tokenEndpoint.url()).clientId("dvara-gw")
                                .clientSecretRef(REF).scopes(List.of("agent.call")).audience("researcher-api")
                                .resource(resource).identityProvider(identityProvider).build())
                        .allowedUsers(allowed)
                        .status(A2aAgentStatus.ACTIVE).build()));
        when(authenticator.authenticate(anyString())).thenReturn(
                ApiKey.builder().id("k1").workspaceId(WORKSPACE).name("ci-key").build());
        when(policy.evaluate(any())).thenReturn(A2aPolicyDecision.ALLOW);
    }

    @AfterEach
    void stopPeer() {
        peer.stop(0);
        tokenEndpoint.close();
    }

    private String endpoint() {
        return "http://127.0.0.1:" + peer.getAddress().getPort() + "/a2a";
    }

    // ---- the gateway, wired as in production but with the peer on loopback ----

    private WorkspaceCredentialResolver ownedCredentials() {
        return new WorkspaceCredentialResolver() {
            @Override public Optional<String> resolveOwned(String workspaceId, String secretKey) {
                return WORKSPACE.equals(workspaceId) ? Optional.ofNullable(owned.get(secretKey)) : Optional.empty();
            }
            @Override public boolean owns(String workspaceId, String secretKey) {
                return WORKSPACE.equals(workspaceId) && owned.containsKey(secretKey);
            }
        };
    }

    /** The peer's card offers one interface, at {@link #peerVersion}, so that is the version each hop uses. */
    private A2aPeerProtocols peerProtocols() {
        A2aPeerProtocols.CardSource cards = new A2aPeerProtocols.CardSource(a -> null, a -> new A2aPeerProtocols.PeerCard(
                Map.of("supportedInterfaces", List.of(Map.of("url", endpoint(), "protocolBinding", "JSONRPC",
                        "protocolVersion", peerVersion))), Instant.now()));
        return new A2aPeerProtocols(new A2aProtocolVersions(true), cards, 1);
    }

    private A2aUpstreamConnector upstream() {
        return new A2aUpstreamConnector(RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory()).build(),
                A2aEndpointTransport.plaintextAllowed());
    }

    private A2aStreamingConnector streamingConnector() {
        return new A2aStreamingConnector(new A2aStreamingProperties(), A2aEndpointTransport.plaintextAllowed(), null,
                RegisteredUpstreamEgress.loopbackAllowedForTests());
    }

    private DefaultA2aGatewayService sendChain() {
        A2aRegistryFilter registry = new A2aRegistryFilter(agents, mock(SecretProvider.class));
        registry.setOwnedCredentials(ownedCredentials());
        registry.setPeerProtocols(peerProtocols());
        registry.setUpstreamOAuth(upstreamOAuth());
        registry.setDeferCredentials(true);   // As production wires it, the exchange at 437
        return new DefaultA2aGatewayService(List.of(new A2aAuditFilter(audit, hops), registry,
                new com.dvarahq.a2a.core.filter.A2aCredentialFilter(registry), upstream()));
    }

    private DefaultA2aTaskService taskService() {
        DefaultA2aTaskService service = new DefaultA2aTaskService(authenticator, agents, mock(SecretProvider.class),
                policy, PASS_THROUGH, audit, hops, upstream(), streamingConnector(), new A2aStreamingProperties());
        service.setOwnedCredentials(ownedCredentials());
        service.setPeerProtocols(peerProtocols());
        service.setUpstreamOAuth(upstreamOAuth());
        return service;
    }

    private DefaultA2aStreamingService streamingService() {
        A2aLoopDetector loops = mock(A2aLoopDetector.class);
        when(loops.evaluate(any())).thenReturn(A2aLoopDetectionResult.NO_LOOP);
        DefaultA2aStreamingService service = new DefaultA2aStreamingService(authenticator, agents,
                mock(SecretProvider.class), policy, PASS_THROUGH, loops, mock(A2aSessionTracker.class), audit, hops,
                streamingConnector(), new A2aStreamingProperties());
        service.setOwnedCredentials(ownedCredentials());
        service.setPeerProtocols(peerProtocols());
        service.setUpstreamOAuth(upstreamOAuth());
        return service;
    }

    // ---- one hop of each kind ----

    private static Map<String, Object> messageParams() {
        Map<String, Object> part = new LinkedHashMap<>(Map.of("kind", "text", "text", "hello"));
        Map<String, Object> message = new LinkedHashMap<>(Map.of("role", "user", "messageId", "m1",
                "parts", new ArrayList<>(List.of(part))));
        return new LinkedHashMap<>(Map.of("message", message));
    }

    private static Map<String, Object> taskParams(String operation) {
        Map<String, Object> params = new LinkedHashMap<>(Map.of("id", "task-1"));
        if (operation.startsWith("tasks/pushNotificationConfig/") && !operation.endsWith("/list")) {
            params.put("pushNotificationConfigId", "cfg-1");
        }
        return params;
    }

    private String callerToken = CALLER_TOKEN;

    // ---- The caller check decides before any token exchange ----

    /** The agent's allowed users; null is none. */
    private com.dvarahq.gateway.core.registry.AllowedCallers allowed;
    /** The exchange's resource; a DVARA agent resource ({@code urn:dvara:a2a:}) is an agent on an enrolled runtime. */
    private String resource;
    /** The customer's identity provider the setting names; null is the control plane's exchange. */
    private com.dvarahq.gateway.core.oauth.UpstreamOAuthIdentityProvider identityProvider;
    private String boundAgent;
    private static final String WRONG_AUDIENCE_TOKEN = "token-for-another-app";

    private final com.dvarahq.gateway.core.auth.UserTokenVerifier userTokens = token -> CALLER_TOKEN.equals(token)
            ? new com.dvarahq.gateway.core.auth.UserTokenVerifier.Verified(
                    new com.dvarahq.gateway.core.auth.UserTokenVerifier.VerifiedUser("http://localhost:8000",
                            "u-priya", "priya@bank.example", List.of("lending-officers")))
            : WRONG_AUDIENCE_TOKEN.equals(token)
                    ? new com.dvarahq.gateway.core.auth.UserTokenVerifier.WrongAudience("http://localhost:8000",
                            "aud is mcp")
                    : new com.dvarahq.gateway.core.auth.UserTokenVerifier.NoUser("no");

    private com.dvarahq.a2a.core.governance.A2aCallerAccess callerAccess() {
        return new com.dvarahq.a2a.core.governance.A2aCallerAccess(userTokens, audit);
    }

    /** The send chain as production wires it: agent at 400, caller check at 435, credential at 437. */
    private DefaultA2aGatewayService checkedSendChain() {
        A2aRegistryFilter registry = new A2aRegistryFilter(agents, mock(SecretProvider.class));
        registry.setOwnedCredentials(ownedCredentials());
        registry.setPeerProtocols(peerProtocols());
        registry.setUpstreamOAuth(upstreamOAuth());
        registry.setDeferCredentials(true);
        return new DefaultA2aGatewayService(List.of(new A2aAuditFilter(audit, hops), registry,
                new com.dvarahq.a2a.core.filter.A2aCallerAccessFilter(callerAccess()),
                new com.dvarahq.a2a.core.filter.A2aCredentialFilter(registry), upstream()));
    }

    private A2aRequest checkedRequest(String operation, Map<String, Object> params) {
        A2aRequest r = request(operation, params);
        r.setBoundAgentId(boundAgent);
        return r;
    }

    private void checkedHop(String operation) {
        switch (operation) {
            case "message/send" -> {
                var response = checkedSendChain().execute(checkedRequest(operation, messageParams()));
                if (response.getErrorCode() != null) {
                    throw new GatewayException(response.getErrorCode(), response.getErrorMessage());
                }
            }
            case "message/stream" -> {
                var service = streamingService();
                service.setCallerAccess(callerAccess());
                service.openStream(checkedRequest(operation, messageParams())).forEachRemaining(e -> { });
            }
            default -> {
                var service = taskService();
                service.setCallerAccess(callerAccess());
                service.execute(checkedRequest(operation, taskParams(operation)));
            }
        }
    }

    private void assertEvent(String eventType) {
        ArgumentCaptor<AuditEvent> written = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(written.capture());
        assertThat(written.getAllValues()).extracting(AuditEvent::eventType).contains(eventType);
    }

    @ParameterizedTest
    @ValueSource(strings = {"message/send", "message/stream", "tasks/get"})
    void anUnlistedCallerIsRefusedWithItsOwnCodeAndNoExchangeIsMade(String operation) {
        allowed = new com.dvarahq.gateway.core.registry.AllowedCallers(null, null, List.of("loan-onboarding"),
                null);
        assertThatThrownBy(() -> checkedHop(operation)).isInstanceOf(GatewayException.class)
                .extracting(e -> ((GatewayException) e).getCode()).isEqualTo("A2A_CALLER_NOT_ALLOWED");
        assertThat(tokenEndpoint.requests()).as("no exchange for a refused caller").isZero();
        assertThat(received).isEmpty();
        assertEvent("A2A_CALLER_NOT_ALLOWED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"message/send", "message/stream", "tasks/get"})
    void aUserTokenForAnotherAppIsRefusedWithItsOwnCodeAndNoExchangeIsMade(String operation) {
        allowed = new com.dvarahq.gateway.core.registry.AllowedCallers(List.of("lending-officers"), null, null,
                null);
        callerToken = WRONG_AUDIENCE_TOKEN;
        assertThatThrownBy(() -> checkedHop(operation)).isInstanceOf(GatewayException.class)
                .extracting(e -> ((GatewayException) e).getCode()).isEqualTo("USER_TOKEN_WRONG_AUDIENCE");
        assertThat(tokenEndpoint.requests()).isZero();
        assertEvent("USER_TOKEN_WRONG_AUDIENCE");
    }

    /**
     * An allowed calling agent of an agent on an enrolled runtime, whose setting still points at the control plane's
     * exchange: refused with the named code, and nothing reaches the control plane or the agent. An exchange at any other
     * authorization server still happens, and names no calling agent or key.
     */
    @Test
    void anAgentPointingAtTheControlPlane_isRefused_andAnotherAuthorizationServerStillExchanges() {
        allowed = new com.dvarahq.gateway.core.registry.AllowedCallers(null, null, List.of("loan-onboarding"),
                null);
        boundAgent = "loan-onboarding";
        resource = "urn:dvara:a2a:" + WORKSPACE + ":researcher";
        assertThatThrownBy(() -> checkedHop("message/send")).isInstanceOf(GatewayException.class)
                .extracting(e -> ((GatewayException) e).getCode())
                .isEqualTo(A2aUpstreamOAuth.IDENTITY_PROVIDER_REQUIRED_CODE);
        assertThat(tokenEndpoint.requests()).as("nothing asked of the control plane's exchange").isZero();
        assertThat(received).isEmpty();
        assertThat(refusals("identity_provider_not_set")).containsEntry("agent_id", "researcher")
                .containsEntry("policy_decision", "DENY");

        resource = null;
        callerToken = CALLER_TOKEN + "-2";
        allowed = null;
        checkedHop("message/send");
        assertThat(tokenEndpoint.requests()).isEqualTo(1);
        assertThat(tokenEndpoint.last().form()).doesNotContainKeys("dvara_calling_agent", "dvara_calling_api_key");
    }

    // ---- A caller with only an API key reaches an agent on an enrolled runtime through the identity provider ----

    private void enrolledRuntimeAgentAtTheIdentityProvider(
            com.dvarahq.gateway.core.oauth.UpstreamOAuthIdentityProvider provider) {
        resource = "urn:dvara:a2a:" + WORKSPACE + ":researcher";
        identityProvider = provider;
        callerToken = null;   // an API key, and no person's token
    }

    @ParameterizedTest(name = "{0} to a {1} peer")
    @CsvSource(textBlock = HOP_PATHS)
    void anApiKeyCaller_reachesTheAgent_withTheGatewaysOwnTokenFromTheIdentityProvider(String operation,
                                                                                         String version) {
        peerVersion = version;
        enrolledRuntimeAgentAtTheIdentityProvider(com.dvarahq.gateway.core.oauth.UpstreamOAuthIdentityProvider.KEYCLOAK);

        A2aHopRecord first = hop(operation);
        A2aHopRecord second = hop(operation);

        String issued = tokenEndpoint.issuedTokens.getFirst();
        assertThat(received).containsExactly("Bearer " + issued, "Bearer " + issued);
        assertThat(tokenEndpoint.requests()).as("the gateway's token is kept").isEqualTo(1);
        assertThat(tokenEndpoint.last().form()).containsEntry("grant_type", "client_credentials")
                .containsEntry("audience", "researcher-api").containsEntry("scope", "agent.call")
                .containsEntry("resource", resource)
                .doesNotContainKeys("subject_token", "dvara_calling_agent", "dvara_calling_api_key");
        assertThat(tokenEndpoint.last().authorization()).startsWith("Basic ");
        for (A2aHopRecord row : List.of(first, second)) {
            assertThat(row.getAuthMode()).isEqualTo("DELEGATED");
            assertThat(row.getDelegationMode()).isEqualTo(A2aUpstreamOAuth.GATEWAY_CLIENT);
            assertThat(String.valueOf(row)).doesNotContain(issued);
        }
        assertNoTokenRecorded();
    }

    @Test
    void theRecordNamesTheApiKey_theWorkspace_andTheGatewaysClient() {
        enrolledRuntimeAgentAtTheIdentityProvider(com.dvarahq.gateway.core.oauth.UpstreamOAuthIdentityProvider.OKTA);
        hop("message/send");

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(events.capture());
        AuditEvent recorded = events.getAllValues().stream()
                .filter(e -> "A2A_DELEGATION_RECORDED".equals(e.eventType())).findFirst().orElseThrow();
        assertThat(recorded.workspaceId()).isEqualTo(WORKSPACE);
        assertThat(recorded.payload()).containsEntry("api_key_id", "k1")
                .containsEntry("delegation_mode", A2aUpstreamOAuth.GATEWAY_CLIENT)
                .containsEntry("actor", "dvara-gw").containsEntry("audience", "researcher-api");
        assertNoTokenRecorded();
    }

    @Test
    void entraIsAskedForTheAgentByScopeAlone() {
        enrolledRuntimeAgentAtTheIdentityProvider(com.dvarahq.gateway.core.oauth.UpstreamOAuthIdentityProvider.ENTRA);
        hop("message/send");
        assertThat(tokenEndpoint.last().form()).containsEntry("grant_type", "client_credentials")
                .containsEntry("scope", "agent.call").doesNotContainKeys("audience", "resource");
    }

    @ParameterizedTest
    @ValueSource(strings = {"message/send", "message/stream", "tasks/get"})
    void anIdentityProviderRefusal_is502_recordsItsErrorCode_andSendsNothing(String operation) {
        enrolledRuntimeAgentAtTheIdentityProvider(com.dvarahq.gateway.core.oauth.UpstreamOAuthIdentityProvider.KEYCLOAK);
        tokenEndpoint.status = 401;
        tokenEndpoint.error = "invalid_client";
        if ("message/send".equals(operation)) {
            var refused = sendChain().execute(request(operation, messageParams()));
            assertThat(refused.getHttpStatus()).isEqualTo(502);
            assertThat(refused.getErrorCode()).isEqualTo(A2aUpstreamOAuth.FAILED_CODE);
            assertThat(refused.getErrorMessage()).contains("invalid_client").doesNotContain("client-s3cr3t");
        } else {
            assertThatThrownBy(() -> hop(operation)).isInstanceOf(GatewayException.class)
                    .extracting(e -> ((GatewayException) e).getCode()).isEqualTo(A2aUpstreamOAuth.FAILED_CODE);
        }
        assertThat(received).isEmpty();
        assertThat(refusals("gateway_client_token_endpoint_status"))
                .containsEntry("delegation_mode", A2aUpstreamOAuth.GATEWAY_CLIENT)
                .containsEntry("provider_error", "invalid_client").containsEntry("actor", "dvara-gw")
                .containsEntry("identity_provider", "KEYCLOAK").containsEntry("agent_id", "researcher");
        assertNoTokenRecorded();
    }

    @Test
    void anApiKeyCallerWithAPersonsToken_isExchangedAtTheIdentityProvider_neverAtTheControlPlane() {
        enrolledRuntimeAgentAtTheIdentityProvider(com.dvarahq.gateway.core.oauth.UpstreamOAuthIdentityProvider.KEYCLOAK);
        callerToken = CALLER_TOKEN;
        boundAgent = "loan-onboarding";
        hop("message/send");
        assertThat(tokenEndpoint.last().form())
                .containsEntry("grant_type", "urn:ietf:params:oauth:grant-type:token-exchange")
                .containsEntry("subject_token", CALLER_TOKEN)
                .doesNotContainKeys("dvara_calling_agent", "dvara_calling_api_key");
    }

    private A2aRequest request(String operation, Map<String, Object> params) {
        return A2aRequest.builder().workspaceId(WORKSPACE).principal("raw-key").apiKeyId("k1")
                .targetAgentId("researcher").operation(operation).params(params).sessionId("s1").traceId("tr1")
                .delegatedToken(callerToken).build();
    }

    /** Runs one hop of the given kind and returns its hop row. */
    private A2aHopRecord hop(String operation) {
        org.mockito.Mockito.clearInvocations(hops);
        switch (operation) {
            case "message/send" -> sendChain().execute(request(operation, messageParams()));
            case "message/stream" -> streamingService().openStream(request(operation, messageParams()))
                    .forEachRemaining(e -> { });
            case "tasks/resubscribe" -> taskService().resubscribe(request(operation, taskParams(operation)))
                    .forEachRemaining(e -> { });
            default -> taskService().execute(request(operation, taskParams(operation)));
        }
        ArgumentCaptor<A2aHopRecord> row = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops, atLeastOnce()).save(row.capture());
        assertThat(row.getAllValues()).as("one hop row for %s", operation).hasSize(1);
        assertThat(row.getValue().getOperation()).isEqualTo(operation);
        return row.getValue();
    }


    private static final String HOP_PATHS = """
            message/send, 0.3
            message/send, 1.0
            message/stream, 0.3
            tasks/get, 0.3
            tasks/get, 1.0
            tasks/resubscribe, 1.0
            tasks/cancel, 0.3
            """;

    @ParameterizedTest(name = "{0} to a {1} peer")
    @CsvSource(textBlock = HOP_PATHS)
    void everyHopPathSendsTheExchangedTokenNeverTheCallersAndRecordsIt(String operation, String version) {
        peerVersion = version;

        A2aHopRecord first = hop(operation);
        A2aHopRecord second = hop(operation);

        String issued = tokenEndpoint.issuedTokens.getFirst();
        assertThat(received).containsExactly("Bearer " + issued, "Bearer " + issued);
        assertThat(String.join(" ", received)).doesNotContain(CALLER_TOKEN);
        assertThat(tokenEndpoint.requests()).as("kept for the same caller").isEqualTo(1);
        assertThat(tokenEndpoint.last().form())
                .containsEntry("grant_type", "urn:ietf:params:oauth:grant-type:token-exchange")
                .containsEntry("subject_token", CALLER_TOKEN)
                .containsEntry("subject_token_type", UpstreamOAuth.ACCESS_TOKEN_TYPE)
                .containsEntry("requested_token_type", UpstreamOAuth.ACCESS_TOKEN_TYPE)
                .containsEntry("audience", "researcher-api").containsEntry("scope", "agent.call");
        assertThat(tokenEndpoint.last().authorization()).startsWith("Basic ");

        for (A2aHopRecord row : List.of(first, second)) {
            assertThat(row.getAuthMode()).isEqualTo("DELEGATED");
            assertThat(row.getDelegationMode()).isEqualTo("exchange");
            assertThat(row.getIssuedTokenFingerprint())
                    .isEqualTo(com.dvarahq.gateway.core.oauth.TokenExchangeAudit.fingerprint(issued));
            assertThat(row.getExchangeAudience()).isEqualTo("researcher-api");
            assertThat(row.getExchangeScopes()).containsExactly("agent.call");
            assertThat(String.valueOf(row)).doesNotContain(issued).doesNotContain(CALLER_TOKEN);
        }
        assertNoTokenRecorded();
    }

    @ParameterizedTest
    @ValueSource(strings = {"message/send", "message/stream", "tasks/get"})
    void anotherCallerGetsItsOwnExchangedToken(String operation) {
        hop(operation);
        callerToken = "token-of-bob";
        hop(operation);

        assertThat(tokenEndpoint.requests()).isEqualTo(2);
        assertThat(received).hasSize(2);
        assertThat(received.get(0)).isNotEqualTo(received.get(1));
        assertThat(tokenEndpoint.received.get(1).form()).containsEntry("subject_token", "token-of-bob");
    }

    @Test
    void theDelegationRecordNamesTheExchangeByFingerprintNeverTheToken() {
        hop("message/send");

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(events.capture());
        Map<String, Object> recorded = events.getAllValues().stream()
                .filter(e -> "A2A_DELEGATION_RECORDED".equals(e.eventType())).findFirst().orElseThrow().payload();
        String issued = tokenEndpoint.issuedTokens.getFirst();
        assertThat(recorded).containsEntry("delegation_mode", "exchange")
                .containsEntry("subject_token_fingerprint",
                        com.dvarahq.gateway.core.oauth.TokenExchangeAudit.fingerprint(CALLER_TOKEN))
                .containsEntry("issued_token_fingerprint",
                        com.dvarahq.gateway.core.oauth.TokenExchangeAudit.fingerprint(issued))
                .containsEntry("actor", "dvara-gw").containsEntry("actor_subject", "dvara-gw")
                .containsEntry("audience", "researcher-api")
                .doesNotContainKey("subject");   // a header token nobody verified is never named
        assertNoTokenRecorded();
    }

    @Test
    void aRefusedCallerTokenIs403AndAnyOtherFailureIs502AndNothingReachesThePeer() {
        tokenEndpoint.status = 400;
        tokenEndpoint.error = "invalid_grant";
        var denied = sendChain().execute(request("message/send", messageParams()));
        assertThat(denied.getHttpStatus()).isEqualTo(403);
        assertThat(denied.getErrorCode()).isEqualTo(A2aUpstreamOAuth.EXCHANGE_DENIED_CODE);

        tokenEndpoint.error = "invalid_target";
        var failed = sendChain().execute(request("message/send", messageParams()));
        assertThat(failed.getHttpStatus()).isEqualTo(502);
        assertThat(failed.getErrorCode()).isEqualTo(A2aUpstreamOAuth.FAILED_CODE);
        assertThat(failed.getErrorMessage()).contains("invalid_target").doesNotContain("client-s3cr3t")
                .doesNotContain(CALLER_TOKEN);

        assertThat(received).isEmpty();
        assertThat(refusals("exchange_invalid_grant")).containsEntry("delegation_mode", "exchange")
                .containsEntry("subject_token_fingerprint",
                        com.dvarahq.gateway.core.oauth.TokenExchangeAudit.fingerprint(CALLER_TOKEN));
        assertNoTokenRecorded();
    }

    @ParameterizedTest
    @ValueSource(strings = {"message/stream", "tasks/get", "tasks/resubscribe"})
    void streamsAndTaskCallsAreRefusedWithTheSameCodesAndSendNothing(String operation) {
        tokenEndpoint.status = 400;
        tokenEndpoint.error = "invalid_grant";
        assertThatThrownBy(() -> hop(operation)).isInstanceOf(GatewayException.class)
                .extracting(e -> ((GatewayException) e).getCode()).isEqualTo(A2aUpstreamOAuth.EXCHANGE_DENIED_CODE);
        assertThat(A2aRpcErrors.httpStatus(A2aUpstreamOAuth.EXCHANGE_DENIED_CODE)).isEqualTo(403);

        tokenEndpoint.error = "server_error";
        assertThatThrownBy(() -> hop(operation)).isInstanceOf(GatewayException.class)
                .extracting(e -> ((GatewayException) e).getCode()).isEqualTo(A2aUpstreamOAuth.FAILED_CODE);
        assertThat(received).isEmpty();
    }

    @Test
    void aDelegatedAgentPassesTheCallersTokenOnlyByExplicitChoiceAndRecordsIt() {
        passthrough = false;
        // no exchange setting and no passthrough: refused, nothing sent
        when(agents.findByAgentIdAndWorkspaceId("researcher", WORKSPACE)).thenAnswer(inv -> Optional.of(
                A2aAgent.builder().id("row-1").agentId("researcher").workspaceId(WORKSPACE)
                        .endpointUrl(endpoint()).authScheme(A2aAuthScheme.HTTP).authMode(A2aAuthMode.DELEGATED)
                        .status(A2aAgentStatus.ACTIVE).build()));
        var refused = sendChain().execute(request("message/send", messageParams()));
        assertThat(refused.getHttpStatus()).isEqualTo(502);
        assertThat(refused.getErrorCode()).isEqualTo("A2A_AUTH_CONFIG_INVALID");
        assertThat(received).isEmpty();

        passthrough = true;
        when(agents.findByAgentIdAndWorkspaceId("researcher", WORKSPACE)).thenAnswer(inv -> Optional.of(
                A2aAgent.builder().id("row-1").agentId("researcher").workspaceId(WORKSPACE)
                        .endpointUrl(endpoint()).authScheme(A2aAuthScheme.HTTP).authMode(A2aAuthMode.DELEGATED)
                        .delegatedPassthrough(true).status(A2aAgentStatus.ACTIVE).build()));
        A2aHopRecord row = hop("message/send");
        assertThat(received).containsExactly("Bearer " + CALLER_TOKEN);
        assertThat(row.getDelegationMode()).isEqualTo("passthrough");
        assertThat(row.getIssuedTokenFingerprint()).isNull();
        assertThat(tokenEndpoint.requests()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"message/stream", "tasks/get"})
    void theCallersOwnApiKeyInTheDelegatedHeaderIsRefusedOnTheDoorwaysThatAuthenticateThemselves(String operation) {
        callerToken = "raw-key";   // the key the caller authenticated with (G1)
        passthrough = true;
        when(agents.findByAgentIdAndWorkspaceId("researcher", WORKSPACE)).thenAnswer(inv -> Optional.of(
                A2aAgent.builder().id("row-1").agentId("researcher").workspaceId(WORKSPACE)
                        .endpointUrl(endpoint()).authScheme(A2aAuthScheme.HTTP).authMode(A2aAuthMode.DELEGATED)
                        .delegatedPassthrough(true).status(A2aAgentStatus.ACTIVE).build()));

        assertThatThrownBy(() -> hop(operation)).isInstanceOf(GatewayException.class)
                .extracting(e -> ((GatewayException) e).getCode()).isEqualTo(A2aTokenPassthrough.CODE);
        assertThat(A2aRpcErrors.httpStatus(A2aTokenPassthrough.CODE)).isEqualTo(400);
        assertThat(received).isEmpty();
    }

    // ---- helpers ----

    private Map<String, Object> refusals(String reason) {
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(refusals, atLeastOnce()).write(events.capture());
        return events.getAllValues().stream().filter(e -> A2aUpstreamOAuth.REFUSED_EVENT.equals(e.eventType()))
                .map(AuditEvent::payload).filter(p -> reason.equals(p.get("reason"))).findFirst().orElseThrow();
    }

    /** No caller token, exchanged token or client secret in any audit record or hop row. */
    private void assertNoTokenRecorded() {
        List<String> payloads = new ArrayList<>();
        try {
            ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
            verify(audit, atLeastOnce()).write(events.capture());
            events.getAllValues().forEach(e -> payloads.add(String.valueOf(e.payload())));
        } catch (AssertionError none) {
            // nothing written
        }
        try {
            ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
            verify(refusals, atLeastOnce()).write(events.capture());
            events.getAllValues().forEach(e -> payloads.add(String.valueOf(e.payload())));
        } catch (AssertionError none) {
            // nothing refused
        }
        for (String payload : payloads) {
            assertThat(payload).doesNotContain(CALLER_TOKEN).doesNotContain("client-s3cr3t");
            for (String token : tokenEndpoint.issuedTokens) {
                assertThat(payload).doesNotContain(token);
            }
        }
    }
}
