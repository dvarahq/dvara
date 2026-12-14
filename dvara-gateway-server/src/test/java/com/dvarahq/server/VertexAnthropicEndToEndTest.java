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
package com.dvarahq.server;

import com.dvarahq.core.metering.TokenUsageRecord;
import com.dvarahq.core.metering.TokenUsageRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

/**
 * Anthropic's models on Vertex AI through the assembled gateway, configured as an operator would:
 * {@code type: vertex-anthropic} with a project, a region and a service account key file. One local stub stands in
 * for both Google's token endpoint and Vertex AI, which takes only the token it issued. The key is made up for the
 * test. Both {@code /v1/chat/completions} and the Messages API are served, streamed and not.
 */
@SpringBootTest(classes = GatewayServerApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("mocktest")
class VertexAnthropicEndToEndTest {

    @TempDir
    static Path configDir;

    static final String KEY = "dvara-e2e-vertex-claude-key";
    static final String ACCESS_TOKEN = "ya29.e2e-claude-token";
    static final String MODEL = "claude-sonnet-4-5@20250929";
    static final String MODELS = "/v1/projects/e2e-project/locations/us-east5/publishers/anthropic/models/";
    static final ObjectMapper JSON = new ObjectMapper();

    static HttpServer stub;
    /** What Vertex AI's stub last received, by method: the path, the Authorization header and the body. */
    static final Map<String, String> paths = new ConcurrentHashMap<>();
    static final Map<String, String> authorizations = new ConcurrentHashMap<>();
    static final Map<String, String> versions = new ConcurrentHashMap<>();
    static final Map<String, String> bodies = new ConcurrentHashMap<>();

    @BeforeAll
    static void startStubAndWriteGatewayYaml() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var serviceAccountKey = generator.generateKeyPair();

        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/token", ex -> answer(ex, 200, "application/json",
                "{\"access_token\":\"" + ACCESS_TOKEN + "\",\"expires_in\":3599,\"token_type\":\"Bearer\"}"));
        stub.createContext("/v1/projects/", VertexAnthropicEndToEndTest::vertex);
        stub.start();

        Map<String, Object> keyFile = new LinkedHashMap<>();
        keyFile.put("type", "service_account");
        keyFile.put("project_id", "e2e-project");
        keyFile.put("private_key_id", "e2e-key-1");
        keyFile.put("private_key", "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(serviceAccountKey.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n");
        keyFile.put("client_email", "gateway@e2e-project.iam.gserviceaccount.com");
        keyFile.put("token_uri", "https://oauth2.googleapis.com/token");
        Path credentials = Files.writeString(configDir.resolve("vertex-key.json"), JSON.writeValueAsString(keyFile));

        Path file = configDir.resolve("gateway.yaml");
        Files.writeString(file, """
                providers:
                  - type: mock
                  - type: vertex-anthropic
                    project: e2e-project
                    region: us-east5
                    base_url: http://127.0.0.1:%d
                    credentials_file: %s
                workspaces:
                  - id: claude-on-vertex
                    name: Claude on Vertex
                    status: ACTIVE
                api_keys:
                  - key_hash: sha256:%s
                    workspace: claude-on-vertex
                    name: vertex-claude-key
                routes:
                  - id: vertex-claude-route
                    model: "vertex-anthropic/*"
                    provider: vertex-anthropic
                  - id: claude-code-on-vertex
                    model: "claude*"
                    provider: vertex-anthropic
                  - id: mock-route
                    model: "mock*"
                    provider: mock
                """.formatted(stub.getAddress().getPort(), credentials, h(KEY)));
        System.setProperty("DVARA_CONFIG_FILE", file.toString());
    }

    @AfterAll
    static void stopStub() {
        System.clearProperty("DVARA_CONFIG_FILE");
        if (stub != null) {
            stub.stop(0);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("dvara.llm-gateway.providers.vertex-anthropic.token-url",
                () -> "http://127.0.0.1:" + stub.getAddress().getPort() + "/token");
        registry.add("dvara.audit.file.path", () -> configDir.resolve("audit.log").toString());
        registry.add("dvara.audit.hmac-secret", () -> "e2e-vertex-claude-audit-secret-for-the-chain");
    }

    /** Vertex AI: only the token Google's stub issued is accepted. */
    private static void vertex(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getRawPath();
        String method = path.substring(path.lastIndexOf(':') + 1);
        try (InputStream in = ex.getRequestBody()) {
            bodies.put(method, new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        paths.put(method, path);
        String authorization = ex.getRequestHeaders().getFirst("Authorization");
        authorizations.put(method, authorization == null ? "" : authorization);
        String version = ex.getRequestHeaders().getFirst("anthropic-version");
        versions.put(method, version == null ? "" : version);
        if (!("Bearer " + ACCESS_TOKEN).equals(authorization)) {
            answer(ex, 401, "application/json",
                    "{\"error\":{\"code\":401,\"message\":\"Request had invalid authentication credentials.\",\"status\":\"UNAUTHENTICATED\"}}");
            return;
        }
        if ("streamRawPredict".equals(method)) {
            answer(ex, 200, "text/event-stream", """
                    event: message_start
                    data: {"type":"message_start","message":{"id":"msg_vtx_s","type":"message","role":"assistant","content":[],"model":"claude-sonnet-4-5","usage":{"input_tokens":21,"output_tokens":1}}}

                    event: content_block_start
                    data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                    event: content_block_delta
                    data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hello"}}

                    event: content_block_delta
                    data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":" from us-east5."}}

                    event: content_block_stop
                    data: {"type":"content_block_stop","index":0}

                    event: message_delta
                    data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":6}}

                    event: message_stop
                    data: {"type":"message_stop"}

                    """);
            return;
        }
        answer(ex, 200, "application/json", """
                {"id": "msg_vtx_1", "type": "message", "role": "assistant", "model": "claude-sonnet-4-5",
                 "content": [{"type": "text", "text": "Hello from us-east5."}],
                 "stop_reason": "end_turn", "usage": {"input_tokens": 15, "output_tokens": 5}}
                """);
    }

    private static void answer(HttpExchange ex, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", type);
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    @Autowired MockMvc mockMvc;
    @Autowired TokenUsageRepository tokenUsageRepository;

    @BeforeEach
    void clearStub() {
        paths.clear();
        authorizations.clear();
        versions.clear();
        bodies.clear();
    }

    @Test
    void aChatCompletionGoesToRawPredict_withTheMintedToken_andIsMetered() throws Exception {
        int rowsBefore = tokenUsageRepository.findByWorkspaceId("claude-on-vertex").size();

        MockHttpServletResponse response = send(chat("vertex-anthropic/" + MODEL, "Say hello.", false));

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        JsonNode answer = JSON.readTree(response.getContentAsString());
        assertThat(answer.at("/choices/0/message/content").asText()).isEqualTo("Hello from us-east5.");
        assertThat(paths.get("rawPredict")).isEqualTo(MODELS + MODEL + ":rawPredict");
        assertThat(authorizations.get("rawPredict")).isEqualTo("Bearer " + ACCESS_TOKEN);
        assertThat(versions.get("rawPredict")).as("the version is in the body").isEmpty();
        JsonNode sent = JSON.readTree(bodies.get("rawPredict"));
        assertThat(sent.path("anthropic_version").asText()).isEqualTo("vertex-2023-10-16");
        assertThat(sent.has("model")).isFalse();
        assertThat(sent.at("/messages/0/content").toString()).contains("Say hello.");

        TokenUsageRecord row = awaitRow("claude-on-vertex", rowsBefore);
        assertThat(row.getProvider()).isEqualTo("vertex-anthropic");
        assertThat(row.getInputTokens()).isEqualTo(15);
        assertThat(row.getOutputTokens()).isEqualTo(5);
    }

    @Test
    void aStreamedChatCompletionComesFromStreamRawPredict() throws Exception {
        String events = stream(chat("vertex-anthropic/" + MODEL, "Greet me.", true));

        assertThat(paths.get("streamRawPredict")).isEqualTo(MODELS + MODEL + ":streamRawPredict");
        assertThat(JSON.readTree(bodies.get("streamRawPredict")).path("stream").asBoolean()).isTrue();
        assertThat(events).contains("Hello").contains(" from us-east5.").contains("[DONE]");
    }

    /** Claude Code pointed at the gateway, on a route to Vertex AI: its body goes on as it came, less the model. */
    @Test
    void aMessagesApiClientIsServedByVertex_onARouteThatNamesIt() throws Exception {
        MockHttpServletResponse response = send(messages("""
                {"model": "%s", "max_tokens": 2048,
                 "thinking": {"type": "enabled", "budget_tokens": 1024},
                 "messages": [{"role": "user", "content": "hello"}]}
                """.formatted(MODEL)));

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        assertThat(paths.get("rawPredict")).isEqualTo(MODELS + MODEL + ":rawPredict");
        JsonNode sent = JSON.readTree(bodies.get("rawPredict"));
        assertThat(sent.path("anthropic_version").asText()).isEqualTo("vertex-2023-10-16");
        assertThat(sent.has("model")).isFalse();
        assertThat(sent.at("/thinking/budget_tokens").asInt()).isEqualTo(1024);
        JsonNode answer = JSON.readTree(response.getContentAsString());
        assertThat(answer.path("id").asText()).as("Vertex's own response, as it came").isEqualTo("msg_vtx_1");
        assertThat(answer.at("/content/0/text").asText()).isEqualTo("Hello from us-east5.");
    }

    @Test
    void aStreamedMessagesRequestComesFromStreamRawPredict() throws Exception {
        String events = stream(messages("""
                {"model": "%s", "max_tokens": 256, "stream": true,
                 "messages": [{"role": "user", "content": "hello"}]}
                """.formatted(MODEL)));

        assertThat(paths.get("streamRawPredict")).isEqualTo(MODELS + MODEL + ":streamRawPredict");
        assertThat(events).contains("message_start").contains(" from us-east5.").contains("message_stop");
    }

    // ---- helpers ------------------------------------------------------------------------------------------

    private static MockHttpServletRequestBuilder chat(String model, String text, boolean stream) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", List.of(Map.of("role", "user", "content", text)));
        if (stream) {
            body.put("stream", true);
        }
        return post("/v1/chat/completions").header("Authorization", "Bearer " + KEY)
                .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body));
    }

    private static MockHttpServletRequestBuilder messages(String body) {
        return post("/v1/messages").header("x-api-key", KEY).header("anthropic-version", "2023-06-01")
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private MockHttpServletResponse send(MockHttpServletRequestBuilder request) throws Exception {
        return mockMvc.perform(request).andReturn().getResponse();
    }

    private String stream(MockHttpServletRequestBuilder request) throws Exception {
        MvcResult started = mockMvc.perform(request).andExpect(request().asyncStarted()).andReturn();
        return mockMvc.perform(asyncDispatch(started)).andReturn().getResponse().getContentAsString();
    }

    /** The usage row written after {@code before} rows, waited for: rows are written after the response. */
    private TokenUsageRecord awaitRow(String workspace, int before) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            var rows = tokenUsageRepository.findByWorkspaceId(workspace);
            if (rows.size() > before) {
                return rows.stream().max(Comparator.comparing(TokenUsageRecord::getTimestamp)).orElseThrow();
            }
            Thread.sleep(50);
        }
        throw new AssertionError("no usage row was written for " + workspace);
    }

    private static String h(String plaintextKey) {
        return com.dvarahq.core.apikey.ApiKeyGenerator.hash(plaintextKey);
    }
}
