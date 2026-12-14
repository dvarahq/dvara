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
import com.dvarahq.a2a.core.upstream.A2aUpstreamSigV4;
import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.apikey.ApiKeyStatus;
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
import com.dvarahq.gateway.core.a2a.A2aPolicyDecision;
import com.dvarahq.gateway.core.a2a.A2aPolicyEngine;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aSessionTracker;
import com.dvarahq.gateway.core.aws.AwsGatewayCredentials;
import com.dvarahq.gateway.core.aws.SigV4Verifier;
import com.dvarahq.gateway.core.aws.UpstreamSigV4;
import com.dvarahq.gateway.core.aws.UpstreamSigV4Interceptor;
import com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An A2A agent behind AWS IAM (AWS_SIGV4), end to end on every hop path: the send chain, streaming and task
 * calls over JSON-RPC and HTTP+JSON, and the public and extended Agent Card fetches, against a local peer that checks
 * every request's signature the way AWS does ({@link SigV4Verifier}, which shares no code with the signer) and
 * answers 403 to one that is unsigned or wrong. The stored key and the gateway's own identity both sign; a rotated key
 * signs the next hop; credentials that cannot be had refuse the hop with nothing sent.
 */
class A2aUpstreamSigV4EndToEndTest {

    private static final String WORKSPACE = "t1";
    private static final String REF = "aws.agentcore-key";
    private static final String KEY = "AKIAA2AUPSTREAM00001";
    private static final String ROTATED = "AKIAA2AUPSTREAM00002";
    private static final String GATEWAY_KEY = "ASIAGATEWAYIDENTITY1";

    private static final PiiEnforcer PASS_THROUGH = new PiiEnforcer() {
        @Override public ChatRequest enforceRequest(ChatRequest r, String t) { return r; }
        @Override public ChatResponse enforceResponse(ChatResponse r, String t) { return r; }
        @Override public ChatRequest stripForCache(ChatRequest r, String t) { return r; }
        @Override public String enforceBlob(String content, String workspaceId) { return content; }
    };

    private final SigV4Verifier verifier = new SigV4Verifier(Map.of(KEY, "a2a/secret+1", ROTATED, "a2a/secret+2",
            GATEWAY_KEY, "gateway-secret"), "us-west-2", "bedrock-agentcore", Instant::now);
    private HttpServer peer;
    private final Map<String, String> owned = new ConcurrentHashMap<>();
    private final A2aAgentRepository agents = mock(A2aAgentRepository.class);
    private final A2aHopRepository hops = mock(A2aHopRepository.class);
    private final A2aAuditWriter audit = mock(A2aAuditWriter.class);
    private final AuditWriter refusals = mock(AuditWriter.class);
    private final A2aCallerAuthenticator authenticator = mock(A2aCallerAuthenticator.class);
    private final A2aPolicyEngine policy = mock(A2aPolicyEngine.class);

    private String peerVersion = "0.3";
    private String binding = "JSONRPC";
    private String credentialRef = REF;
    private UpstreamSigV4 sigv4 = UpstreamSigV4.builder().region("us-west-2").service("bedrock-agentcore").build();
    private AwsGatewayCredentials gateway = gateway(false);

    @BeforeEach
    void startPeer() throws Exception {
        owned.put(REF, KEY + ":a2a/secret+1");
        peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        peer.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String answer;
            boolean stream = false;
            if (path.equals("/.well-known/agent-card.json")) {
                answer = "{\"name\":\"AgentCore\",\"protocolVersion\":\"0.3.0\",\"url\":\"" + endpoint() + "\","
                        + "\"supportsAuthenticatedExtendedCard\":true,\"skills\":[{\"id\":\"summarize\"}]}";
            } else if (body.contains("agent/getAuthenticatedExtendedCard")) {
                answer = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"name\":\"AgentCore (extended)\","
                        + "\"protocolVersion\":\"0.3.0\",\"skills\":[{\"id\":\"summarize\"},{\"id\":\"admin\"}]}}";
            } else {
                boolean v1 = "1.0".equals(peerVersion);
                boolean rest = !body.contains("\"jsonrpc\"");
                stream = body.contains("\"method\":\"message/stream\"") || body.contains("\"method\":\"tasks/resubscribe\"")
                        || body.contains("\"method\":\"SendStreamingMessage\"") || body.contains("\"method\":\"SubscribeToTask\"")
                        || path.endsWith(":stream") || path.endsWith(":subscribe");
                boolean send = body.contains("\"method\":\"message/") || body.contains("\"method\":\"SendMessage\"")
                        || body.contains("\"method\":\"SendStreamingMessage\"") || path.contains("/message:");
                String message = v1
                        ? "{\"message\":{\"messageId\":\"r1\",\"role\":\"ROLE_AGENT\",\"parts\":[{\"text\":\"ok\"}]}}"
                        : "{\"kind\":\"message\",\"messageId\":\"r1\",\"role\":\"agent\",\"parts\":[{\"kind\":\"text\",\"text\":\"ok\"}]}";
                String task = v1
                        ? "{\"id\":\"task-1\",\"contextId\":\"ctx-1\",\"status\":{\"state\":\"TASK_STATE_COMPLETED\"}}"
                        : "{\"id\":\"task-1\",\"contextId\":\"ctx-1\",\"kind\":\"task\",\"status\":{\"state\":\"completed\"}}";
                String result = send ? message : (v1 && stream ? "{\"task\":" + task + "}" : task);
                answer = rest ? result : "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":" + result + "}";
            }
            byte[] reply = (stream ? "data: " + answer + "\n\n" : answer).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", stream ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        }).getFilters().add(verifier.filter());
        peer.start();

        when(agents.findByAgentIdAndWorkspaceId("researcher", WORKSPACE)).thenAnswer(inv -> Optional.of(
                A2aAgent.builder().id("row-1").agentId("researcher").workspaceId(WORKSPACE)
                        .endpointUrl(endpoint()).authScheme(A2aAuthScheme.AWS_SIGV4).authMode(A2aAuthMode.STORED)
                        .credentialRef(credentialRef).upstreamSigV4(sigv4).status(A2aAgentStatus.ACTIVE).build()));
        when(authenticator.authenticate(anyString())).thenReturn(
                ApiKey.builder().id("k1").workspaceId(WORKSPACE).name("ci-key").build());
        when(policy.evaluate(any())).thenReturn(A2aPolicyDecision.ALLOW);
    }

    @AfterEach
    void stopPeer() {
        peer.stop(0);
    }

    private static final String HOP_PATHS = """
            message/send, 0.3, JSONRPC
            message/send, 1.0, JSONRPC
            message/send, 1.0, HTTP+JSON
            message/stream, 0.3, JSONRPC
            message/stream, 1.0, HTTP+JSON
            tasks/get, 0.3, JSONRPC
            tasks/get, 1.0, HTTP+JSON
            tasks/resubscribe, 1.0, JSONRPC
            """;

    @ParameterizedTest(name = "{0} to a {1} {2} peer")
    @CsvSource(textBlock = HOP_PATHS)
    void everyHopPathIsSignedAndRecordedByFingerprint(String operation, String version, String peerBinding) {
        peerVersion = version;
        binding = peerBinding;

        A2aHopRecord row = hop(operation);

        assertThat(verifier.allValid()).as(String.valueOf(verifier.checked)).isTrue();
        assertThat(verifier.checked).hasSize(1).allMatch(c -> KEY.equals(c.accessKeyId()));
        assertThat(verifier.checked.getFirst().header("X-API-Key")).isNull();
        if ("HTTP+JSON".equals(peerBinding)) {
            assertThat(verifier.checked.getFirst().path()).as("the REST route").isNotEqualTo("/a2a");
        }
        assertThat(row.getCredentialFingerprint()).isEqualTo(CredentialFingerprint.of(KEY + ":a2a/secret+1"));
        assertThat(row.getAuthScheme()).isEqualTo("AWS_SIGV4");
    }

    @ParameterizedTest
    @ValueSource(strings = {"message/send", "message/stream", "tasks/get"})
    void aRotatedKeySignsTheNextHop(String operation) {
        hop(operation);
        owned.put(REF, "{\"AccessKeyId\":\"" + ROTATED + "\",\"SecretAccessKey\":\"a2a/secret+2\"}");

        hop(operation);

        assertThat(verifier.allValid()).isTrue();
        assertThat(verifier.checked).extracting(SigV4Verifier.Checked::accessKeyId).containsExactly(KEY, ROTATED);
    }

    @Test
    void theGatewaysOwnIdentitySignsWhenAnOperatorAllowsIt() {
        credentialRef = null;
        sigv4 = sigv4.toBuilder().credentials(UpstreamSigV4.Source.GATEWAY).build();
        gateway = gateway(true);

        hop("message/send");

        assertThat(verifier.allValid()).isTrue();
        assertThat(verifier.checked.getFirst().accessKeyId()).isEqualTo(GATEWAY_KEY);
        assertThat(verifier.checked.getFirst().sessionToken()).isEqualTo("gateway-session");
    }

    @Test
    void theGatewaysIdentityIsRefusedWhileItIsSwitchedOff() {
        credentialRef = null;
        sigv4 = sigv4.toBuilder().credentials(UpstreamSigV4.Source.GATEWAY).build();

        A2aResponse response = sendChain().execute(request("message/send", messageParams()));

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo(A2aUpstreamSigV4.FAILED_CODE);
        assertThat(verifier.checked).isEmpty();
        assertThat(refusal().payload()).containsEntry("reason", "sigv4_gateway_credentials_disabled")
                .containsEntry("credential_source", "aws_gateway_credentials")
                .containsEntry("aws_service", "bedrock-agentcore");
    }

    @Test
    void aStoredCredentialThatIsNotAnAwsKeyRefusesTheSendAndLeaksNothing() {
        owned.put(REF, "a-plain-bearer-token");

        A2aResponse response = sendChain().execute(request("message/send", messageParams()));

        assertThat(response.getErrorCode()).isEqualTo(A2aUpstreamSigV4.FAILED_CODE);
        assertThat(verifier.checked).isEmpty();
        assertThat(refusal().payload()).containsEntry("reason", "sigv4_credential_invalid");
        assertThat(String.valueOf(refusal().payload())).doesNotContain("a-plain-bearer-token");
    }

    @ParameterizedTest
    @ValueSource(strings = {"message/stream", "tasks/get", "tasks/resubscribe"})
    void streamsAndTaskCallsAreRefusedWithTheSameCode(String operation) {
        owned.clear();

        assertThatThrownBy(() -> hop(operation)).isInstanceOf(GatewayException.class)
                .extracting(e -> ((GatewayException) e).getCode()).isEqualTo(A2aUpstreamSigV4.FAILED_CODE);
        assertThat(verifier.checked).isEmpty();
    }

    /** The public card and the extended card are both asked for signed: AgentCore keeps both behind IAM. */
    @Test
    void thePublicAndTheExtendedAgentCardAreFetchedSigned() {
        ApiKeyRepository apiKeys = mock(ApiKeyRepository.class);
        when(apiKeys.findByKeyHash(any())).thenReturn(Optional.of(ApiKey.builder()
                .id("k1").workspaceId(WORKSPACE).name("ci-key").status(ApiKeyStatus.ACTIVE).build()));
        A2aDiscoveryProperties properties = new A2aDiscoveryProperties();
        properties.setCardTtlSeconds(3600);
        DefaultA2aDiscoveryService discovery = new DefaultA2aDiscoveryService(new A2aCallerAuthenticator(apiKeys),
                agents, audit, RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory())
                        .requestInterceptor(new UpstreamSigV4Interceptor()).build(), properties);
        discovery.setCredentials(mock(SecretProvider.class), ownedCredentials());
        discovery.setUpstreamSigV4(sigV4());
        discovery.setTransport(A2aEndpointTransport.plaintextAllowed());

        Map<String, Object> card = discovery.discoverCard("researcher", "raw", false);

        assertThat(card).containsEntry("x-dvara-card-kind", "EXTENDED");
        assertThat(verifier.allValid()).as(String.valueOf(verifier.checked)).isTrue();
        assertThat(verifier.checked).extracting(SigV4Verifier.Checked::path)
                .containsExactly("/.well-known/agent-card.json", "/a2a");
    }

    // ---- the gateway, wired as in production but with the peer on loopback ----

    private String endpoint() {
        return "http://127.0.0.1:" + peer.getAddress().getPort() + "/a2a";
    }

    private static AwsGatewayCredentials gateway(boolean enabled) {
        Map<String, String> env = Map.of("AWS_ACCESS_KEY_ID", GATEWAY_KEY, "AWS_SECRET_ACCESS_KEY", "gateway-secret",
                "AWS_SESSION_TOKEN", "gateway-session");
        return new AwsGatewayCredentials(enabled, env::get, HttpClient.newHttpClient(), Clock.systemUTC(),
                "http://127.0.0.1:9", "http://127.0.0.1:9", "http://127.0.0.1:9");
    }

    private A2aUpstreamSigV4 sigV4() {
        return new A2aUpstreamSigV4(gateway, null, refusals);
    }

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

    private A2aPeerProtocols peerProtocols() {
        A2aPeerProtocols.CardSource cards = new A2aPeerProtocols.CardSource(a -> null, a -> new A2aPeerProtocols.PeerCard(
                Map.of("supportedInterfaces", List.of(Map.of("url", endpoint(), "protocolBinding", binding,
                        "protocolVersion", peerVersion))), Instant.now()));
        return new A2aPeerProtocols(new A2aProtocolVersions(true), cards, 1);
    }

    /** As production builds it: the connector adds the signing interceptor to the client it is given. */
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
        registry.setUpstreamSigV4(sigV4());
        return new DefaultA2aGatewayService(List.of(new A2aAuditFilter(audit, hops), registry, upstream()));
    }

    private DefaultA2aTaskService taskService() {
        DefaultA2aTaskService service = new DefaultA2aTaskService(authenticator, agents, mock(SecretProvider.class),
                policy, PASS_THROUGH, audit, hops, upstream(), streamingConnector(), new A2aStreamingProperties());
        service.setOwnedCredentials(ownedCredentials());
        service.setPeerProtocols(peerProtocols());
        service.setUpstreamSigV4(sigV4());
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
        service.setUpstreamSigV4(sigV4());
        return service;
    }

    private static Map<String, Object> messageParams() {
        Map<String, Object> part = new LinkedHashMap<>(Map.of("kind", "text", "text", "hello"));
        Map<String, Object> message = new LinkedHashMap<>(Map.of("role", "user", "messageId", "m1",
                "parts", new ArrayList<>(List.of(part))));
        return new LinkedHashMap<>(Map.of("message", message));
    }

    private A2aRequest request(String operation, Map<String, Object> params) {
        return A2aRequest.builder().workspaceId(WORKSPACE).principal("raw-key").targetAgentId("researcher")
                .operation(operation).params(params).sessionId("s1").traceId("tr1").build();
    }

    private A2aHopRecord hop(String operation) {
        org.mockito.Mockito.clearInvocations(hops, audit);
        switch (operation) {
            case "message/send" -> {
                A2aResponse response = sendChain().execute(request(operation, messageParams()));
                assertThat(response.getHttpStatus()).as("send: %s", response.getErrorMessage()).isEqualTo(200);
            }
            case "message/stream" -> streamingService().openStream(request(operation, messageParams()))
                    .forEachRemaining(e -> { });
            case "tasks/resubscribe" -> taskService().resubscribe(request(operation, Map.of("id", "task-1")))
                    .forEachRemaining(e -> { });
            default -> taskService().execute(request(operation, new LinkedHashMap<>(Map.of("id", "task-1"))));
        }
        ArgumentCaptor<A2aHopRecord> row = ArgumentCaptor.forClass(A2aHopRecord.class);
        verify(hops, atLeastOnce()).save(row.capture());
        return row.getValue();
    }

    private AuditEvent refusal() {
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(refusals, atLeastOnce()).write(events.capture());
        return events.getAllValues().stream().filter(e -> A2aUpstreamSigV4.REFUSED_EVENT.equals(e.eventType()))
                .findFirst().orElseThrow();
    }
}
