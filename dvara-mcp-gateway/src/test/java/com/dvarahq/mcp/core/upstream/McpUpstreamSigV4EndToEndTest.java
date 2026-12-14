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
package com.dvarahq.mcp.core.upstream;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.gateway.core.aws.AwsClockSkew;
import com.dvarahq.gateway.core.aws.AwsGatewayCredentials;
import com.dvarahq.gateway.core.aws.SigV4Verifier;
import com.dvarahq.gateway.core.aws.UpstreamSigV4;
import com.dvarahq.gateway.core.aws.UpstreamSigV4Interceptor;
import com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver;
import com.dvarahq.gateway.core.mcp.McpAuthMode;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.gateway.core.mcp.McpUpstreamAuth;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import com.dvarahq.mcp.core.filter.McpRegistryFilter;
import com.dvarahq.gateway.core.mcp.McpServerCache;
import com.dvarahq.mcp.core.sync.DefaultMcpToolSyncService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An MCP server behind AWS IAM, end to end: the real registry filter resolves the AWS key, the real connectors
 * send, and every server below checks each request's signature the way AWS does ({@link SigV4Verifier}, which shares
 * no code with the signer) and answers 403 to one that is unsigned or wrong. Every transport is covered: 2026-07-28,
 * Streamable HTTP on a handshake revision with an SSE answer and the session's GET and DELETE, legacy SSE (its GET
 * stream and its POSTs with a query string), the REST and REST bridge connectors, and the tool sync.
 */
class McpUpstreamSigV4EndToEndTest {

    private static final String KEY = "AKIAMCPUPSTREAM00001";
    private static final String ROTATED = "AKIAMCPUPSTREAM00002";
    private static final String GATEWAY_KEY = "ASIAGATEWAYIDENTITY1";
    private static final RegisteredUpstreamEgress LOOPBACK = RegisteredUpstreamEgress.loopbackAllowedForTests();

    private final SigV4Verifier verifier = new SigV4Verifier(Map.of(KEY, "mcp/secret+1", ROTATED, "mcp/secret+2",
            GATEWAY_KEY, "gateway-secret"), "us-east-1", "bedrock-agentcore", Instant::now);
    private final NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector(null, LOOPBACK);
    private final McpServerCache cache = mock(McpServerCache.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final McpRegistryFilter filter = new McpRegistryFilter(cache, mock(SecretProvider.class),
            ObservationRegistry.NOOP);
    private final Map<String, String> secrets = new HashMap<>(Map.of(
            "aws.key", KEY + ":mcp/secret+1",
            "aws.not-a-key", "just-a-bearer-token"));
    private final WorkspaceCredentialResolver owned = new WorkspaceCredentialResolver() {
        @Override
        public Optional<String> resolveOwned(String workspaceId, String secretKey) {
            return Optional.ofNullable(secrets.get(secretKey));
        }

        @Override
        public boolean owns(String workspaceId, String secretKey) {
            return secrets.containsKey(secretKey);
        }
    };
    private StatelessStubServer upstream;
    private HttpServer other;

    McpUpstreamSigV4EndToEndTest() {
        filter.setOwnedCredentials(owned);
        filter.setAuditWriter(audit);
    }

    @AfterEach
    void stop() {
        connector.evictAll();
        if (upstream != null) {
            upstream.close();
        }
        if (other != null) {
            other.stop(0);
        }
    }

    // --- each transport -----------------------------------------------------------------------------------------------

    @Test
    void streamableHttpOn2026_07_28_signsTheProbeAndTheCall() throws Exception {
        upstream = signedStub(List.of(StatelessStubServer.MODERN));

        McpResponse response = call(server(McpTransport.STREAMABLE_HTTP, upstream.url()));

        assertThat(response.getHttpStatus()).as(String.valueOf(response.getErrorMessage())).isEqualTo(200);
        assertSignedBy(KEY);
        assertThat(upstream.last("tools/call").header("Authorization")).startsWith("AWS4-HMAC-SHA256 ")
                .doesNotContain("Bearer");
        assertThat(upstream.count("server/discover")).isPositive();
    }

    /** The session's POSTs, its event-stream answer, and the DELETE that ends it are all signed. */
    @Test
    void streamableHttpOnAHandshakeRevision_signsTheSessionAndAStreamedAnswer() throws Exception {
        upstream = signedStub(List.of("2025-11-25"));

        McpResponse response = call(server(McpTransport.STREAMABLE_HTTP, upstream.url()),
                Map.of("tag", "x"), true);
        connector.evictAll();   // closes the session: its DELETE is signed too

        assertThat(response.getHttpStatus()).as(String.valueOf(response.getErrorMessage())).isEqualTo(200);
        assertThat(String.valueOf(response.getBody())).contains("handshake echo");
        assertSignedBy(KEY);
        assertThat(upstream.count("initialize")).isEqualTo(1);
        assertThat(verifier.checked).extracting(SigV4Verifier.Checked::method).contains("POST", "DELETE");
    }

    @Test
    void legacySse_signsTheEventStreamGetAndEachPostWithItsQueryString() throws Exception {
        String url = startLegacySse();

        McpResponse response = call(server(McpTransport.SSE, url));

        assertThat(response.getHttpStatus()).as(String.valueOf(response.getErrorMessage())).isEqualTo(200);
        assertSignedBy(KEY);
        assertThat(verifier.checked).extracting(SigV4Verifier.Checked::method).contains("GET", "POST");
        assertThat(verifier.checked).filteredOn(c -> c.method().equals("POST"))
                .allMatch(c -> "sessionId=s1".equals(c.query()));
    }

    @Test
    void theRestConnectorSignsTheBodyItSends() throws Exception {
        String url = startPlain("{\"content\":[{\"type\":\"text\",\"text\":\"rest\"}]}");
        McpServer server = server(McpTransport.REST, url);
        RestMcpUpstreamConnector rest = new RestMcpUpstreamConnector(RestClient.builder()
                .requestFactory(LOOPBACK.http().build().requestFactory())
                .requestInterceptor(new UpstreamSigV4Interceptor()).build());

        when(cache.get("aws", "ws-1")).thenReturn(Optional.of(server));
        McpResponse response = filter.filter(caller(server), rest::forward);

        assertThat(response.getHttpStatus()).as(String.valueOf(response.getErrorMessage())).isEqualTo(200);
        assertSignedBy(KEY);
        assertThat(verifier.checked.getFirst().signedHeaders()).contains("content-type");
    }

    @Test
    void theRestBridgeSignsAPathAndQueryItBuilt() throws Exception {
        String url = startPlain("{\"id\":7}");
        McpServer server = server(McpTransport.REST_BRIDGE, url).toBuilder().openApiSpec("""
                openapi: 3.0.0
                info: { title: Pets, version: 1.0.0 }
                paths:
                  /pets/{petId}:
                    get:
                      operationId: getPet
                      parameters:
                        - { name: petId, in: path, required: true, schema: { type: string } }
                        - { name: verbose, in: query, schema: { type: string } }
                """).toolCatalog(List.of(McpToolDefinition.builder().name("getPet").build())).build();
        RestBridgeUpstreamConnector bridge = new RestBridgeUpstreamConnector(RestClient.builder()
                .requestFactory(LOOPBACK.http().build().requestFactory())
                .requestInterceptor(new UpstreamSigV4Interceptor()).build(), new OpenApiToolSynthesizer());
        McpRequest request = caller(server);
        request.setToolName("getPet");
        request.setBody(new LinkedHashMap<>(Map.of("name", "getPet",
                "arguments", Map.of("petId", "a b/c", "verbose", "yes please"))));

        when(cache.get("aws", "ws-1")).thenReturn(Optional.of(server));
        McpResponse response = filter.filter(request, bridge::forward);

        assertThat(response.getHttpStatus()).as(String.valueOf(response.getErrorMessage())).isEqualTo(200);
        assertSignedBy(KEY);
        assertThat(verifier.checked.getFirst().path()).isEqualTo("/pets/a%20b%2Fc");
        assertThat(verifier.checked.getFirst().query()).isEqualTo("verbose=yes%20please");
    }

    @Test
    void theToolSyncIsSignedAsACallIs() throws Exception {
        upstream = signedStub(List.of(StatelessStubServer.MODERN));
        upstream.tools = List.of(Map.of("name", "echo", "inputSchema", Map.of("type", "object")));
        DefaultMcpToolSyncService sync = new DefaultMcpToolSyncService(RestClient.create(),
                new OpenApiToolSynthesizer(), connector, mock(SecretProvider.class));
        sync.setOwnedCredentials(owned);

        List<McpToolDefinition> tools = sync.syncTools(server(McpTransport.STREAMABLE_HTTP, upstream.url()));

        assertThat(tools).extracting(McpToolDefinition::getName).containsExactly("echo");
        assertSignedBy(KEY);
    }

    // --- credentials --------------------------------------------------------------------------------------------------

    @Test
    void theGatewaysOwnIdentitySignsWhenAnOperatorAllowsIt() throws Exception {
        upstream = signedStub(List.of(StatelessStubServer.MODERN));
        filter.setGatewayCredentials(gateway(true));
        McpServer server = server(McpTransport.STREAMABLE_HTTP, upstream.url());
        server.setCredentialRef(null);
        server.setUpstreamAuth(McpUpstreamAuth.builder().sigv4(sigv4().toBuilder()
                .credentials(UpstreamSigV4.Source.GATEWAY).build()).build());

        McpResponse response = call(server);

        assertThat(response.getHttpStatus()).as(String.valueOf(response.getErrorMessage())).isEqualTo(200);
        assertSignedBy(GATEWAY_KEY);
        assertThat(verifier.checked.getFirst().sessionToken()).isEqualTo("gateway-session");
        assertThat(events("MCP_CREDENTIAL_IN_USE").getFirst().payload())
                .containsEntry("credential_source", "aws_gateway_credentials")
                .doesNotContainKey("credential_ref");
        assertNothingLeaked("gateway-secret", "gateway-session");
    }

    @Test
    void theGatewaysIdentityIsRefusedWhileItIsSwitchedOff() throws Exception {
        upstream = signedStub(List.of(StatelessStubServer.MODERN));
        filter.setGatewayCredentials(gateway(false));
        McpServer server = server(McpTransport.STREAMABLE_HTTP, upstream.url());
        server.setCredentialRef(null);
        server.setUpstreamAuth(McpUpstreamAuth.builder().sigv4(sigv4().toBuilder()
                .credentials(UpstreamSigV4.Source.GATEWAY).build()).build());

        McpResponse response = call(server);

        assertRefused(response, "sigv4_gateway_credentials_disabled");
    }

    @Test
    void aStoredCredentialThatIsNotAnAwsKeyRefusesTheCallAndSendsNothing() throws Exception {
        upstream = signedStub(List.of(StatelessStubServer.MODERN));
        McpServer server = server(McpTransport.STREAMABLE_HTTP, upstream.url());
        server.setCredentialRef("aws.not-a-key");

        McpResponse response = call(server);

        assertRefused(response, "sigv4_credential_invalid");
        assertNothingLeaked("just-a-bearer-token");
    }

    @Test
    void aCredentialThatDoesNotResolveRefusesTheCall() throws Exception {
        upstream = signedStub(List.of(StatelessStubServer.MODERN));
        McpServer server = server(McpTransport.STREAMABLE_HTTP, upstream.url());
        server.setCredentialRef("aws.gone");

        assertRefused(call(server), "sigv4_credential_unresolved");
    }

    /** A rotated access key is used on the next call, and on a handshake revision opens a new session. */
    @Test
    void aRotatedKeySignsTheNextCallAndIsRecordedByFingerprint() throws Exception {
        upstream = signedStub(List.of("2025-11-25"));
        McpServer server = server(McpTransport.STREAMABLE_HTTP, upstream.url());
        call(server);

        secrets.put("aws.key", "{\"accessKeyId\":\"" + ROTATED + "\",\"secretAccessKey\":\"mcp/secret+2\"}");
        McpResponse second = call(server);

        assertThat(second.getHttpStatus()).isEqualTo(200);
        assertThat(verifier.allValid()).isTrue();
        assertThat(verifier.checked.getLast().accessKeyId()).isEqualTo(ROTATED);
        assertThat(upstream.count("initialize")).isEqualTo(2);
        List<AuditEvent> inUse = events("MCP_CREDENTIAL_IN_USE");
        assertThat(inUse).hasSize(2);
        assertThat(inUse.get(1).payload()).containsEntry("reason", "credential_changed")
                .containsEntry("credential_source", "aws_stored_credentials")
                .containsEntry("credential_ref", "aws.key");
        assertNothingLeaked("mcp/secret+1", "mcp/secret+2");
    }

    /** A gateway clock ten minutes slow: the first call is refused by the upstream, the next is signed in its time. */
    @Test
    void aSlowGatewayClockIsCorrectedFromTheUpstreamsRefusal() throws Exception {
        upstream = signedStub(List.of(StatelessStubServer.MODERN));
        connector.setClockSkew(new AwsClockSkew(Clock.offset(Clock.systemUTC(), Duration.ofMinutes(-10))));
        McpServer server = server(McpTransport.STREAMABLE_HTTP, upstream.url());

        McpResponse first = call(server);
        McpResponse second = call(server);

        assertThat(first.getHttpStatus()).isNotEqualTo(200);
        assertThat(verifier.checked.getFirst().reason()).contains("skewed");
        assertThat(second.getHttpStatus()).as(String.valueOf(second.getErrorMessage())).isEqualTo(200);
        assertThat(verifier.checked.getLast().valid()).isTrue();
    }

    // --- helpers ------------------------------------------------------------------------------------------------------

    private StatelessStubServer signedStub(List<String> versions) throws IOException {
        StatelessStubServer stub = new StatelessStubServer(versions);
        stub.addFilter(verifier.filter());
        return stub;
    }

    private McpResponse call(McpServer server) {
        return call(server, Map.of(), false);
    }

    private McpResponse call(McpServer server, Map<String, Object> arguments, boolean sse) {
        if (upstream != null) {
            upstream.sse = sse;
        }
        when(cache.get("aws", "ws-1")).thenReturn(Optional.of(server));
        return filter.filter(caller(server, arguments), connector::forward);
    }

    private void assertSignedBy(String keyId) {
        assertThat(verifier.allValid()).as(String.valueOf(verifier.checked)).isTrue();
        assertThat(verifier.checked).allMatch(c -> keyId.equals(c.accessKeyId()));
    }

    private void assertRefused(McpResponse response, String reason) {
        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo(McpUpstreamSigV4.FAILED_CODE);
        assertThat(verifier.checked).isEmpty();
        assertThat(events(McpRegistryFilter.UPSTREAM_AUTH_REFUSED_EVENT).getFirst().payload())
                .containsEntry("reason", reason).containsEntry("upstream_auth", "sigv4")
                .containsEntry("aws_service", "bedrock-agentcore");
    }

    private void assertNothingLeaked(String... secretsNotToSee) {
        ArgumentCaptor<AuditEvent> all = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(all.capture());
        for (AuditEvent e : all.getAllValues()) {
            for (String secret : secretsNotToSee) {
                assertThat(String.valueOf(e.payload())).doesNotContain(secret);
            }
        }
    }

    private List<AuditEvent> events(String type) {
        ArgumentCaptor<AuditEvent> all = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(all.capture());
        return all.getAllValues().stream().filter(e -> type.equals(e.eventType())).toList();
    }

    private static AwsGatewayCredentials gateway(boolean enabled) {
        Map<String, String> env = Map.of("AWS_ACCESS_KEY_ID", GATEWAY_KEY, "AWS_SECRET_ACCESS_KEY", "gateway-secret",
                "AWS_SESSION_TOKEN", "gateway-session");
        return new AwsGatewayCredentials(enabled, env::get, HttpClient.newHttpClient(), Clock.systemUTC(),
                "http://127.0.0.1:9", "http://127.0.0.1:9", "http://127.0.0.1:9");
    }

    private static UpstreamSigV4 sigv4() {
        return UpstreamSigV4.builder().region("us-east-1").service("bedrock-agentcore").build();
    }

    private static McpServer server(McpTransport transport, String url) {
        return McpServer.builder().id("row-aws").serverId("aws").workspaceId("ws-1").transport(transport).url(url)
                .endpointPath(transport == McpTransport.STREAMABLE_HTTP ? "/mcp" : null)
                .status(McpServerStatus.ACTIVE).authMode(McpAuthMode.STORED).credentialRef("aws.key")
                .upstreamAuth(McpUpstreamAuth.builder().sigv4(sigv4()).build())
                .toolCatalog(List.of(McpToolDefinition.builder().name("echo").build())).build();
    }

    private static McpRequest caller(McpServer server) {
        return caller(server, Map.of());
    }

    private static McpRequest caller(McpServer server, Map<String, Object> arguments) {
        return McpRequest.builder().workspaceId("ws-1").serverId("aws").operation("tools/call").toolName("echo")
                .body(new LinkedHashMap<>(Map.of("name", "echo", "arguments", arguments)))
                .resolvedServer(server).userId("key-name").apiKeyId("key-1").traceId("t-1").build();
    }

    /** A server answering every request with {@code json}, behind the verifier. */
    private String startPlain(String json) throws IOException {
        other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        other.createContext("/", exchange -> {
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        }).getFilters().add(verifier.filter());
        other.start();
        return "http://127.0.0.1:" + other.getAddress().getPort();
    }

    private static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*(\"[^\"]*\"|\\d+)");

    /** A 2024-11-05 server: an event stream on GET that names the POST endpoint, and the answers on that stream. */
    private String startLegacySse() throws IOException {
        BlockingQueue<String> answers = new LinkedBlockingQueue<>();
        other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        other.setExecutor(Executors.newCachedThreadPool());
        other.createContext("/", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                stream(exchange, answers);
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Matcher id = ID.matcher(body);
            if (id.find()) {
                String result = body.contains("\"initialize\"")
                        ? "{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{\"tools\":{}},"
                                + "\"serverInfo\":{\"name\":\"legacy\",\"version\":\"1\"}}"
                        : body.contains("\"tools/call\"")
                                ? "{\"content\":[{\"type\":\"text\",\"text\":\"pong\"}],\"isError\":false}" : "{}";
                answers.add("{\"jsonrpc\":\"2.0\",\"id\":" + id.group(1) + ",\"result\":" + result + "}");
            }
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        }).getFilters().add(verifier.filter());
        other.start();
        return "http://127.0.0.1:" + other.getAddress().getPort();
    }

    private static void stream(HttpExchange exchange, BlockingQueue<String> answers) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream out = exchange.getResponseBody()) {
            write(out, "event: endpoint\ndata: /message?sessionId=s1\n\n");
            while (true) {
                String answer = answers.poll(100, TimeUnit.MILLISECONDS);
                write(out, answer != null ? "event: message\ndata: " + answer + "\n\n" : ": keep-alive\n\n");
            }
        } catch (IOException | InterruptedException gatewayLetGo) {
            // the gateway closed the stream
        }
    }

    private static void write(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    @SuppressWarnings("unused")
    private static List<String> methods(List<SigV4Verifier.Checked> checked) {
        List<String> out = new ArrayList<>();
        checked.forEach(c -> out.add(c.method() + " " + c.path()));
        return out;
    }
}
