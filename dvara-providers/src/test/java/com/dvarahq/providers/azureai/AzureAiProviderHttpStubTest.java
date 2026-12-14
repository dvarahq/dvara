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
package com.dvarahq.providers.azureai;

import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.SseChunk;
import com.dvarahq.core.secret.SecretProvider;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Azure AI Foundry over a real HTTP connection to a local stub of its inference endpoint: the request line, the
 * {@code api-key} header and the body arrive as Azure would see them, and a streamed answer is read off the socket.
 */
class AzureAiProviderHttpStubTest {

    private HttpServer server;
    private final Map<String, String> seen = new ConcurrentHashMap<>();

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/models/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            seen.put("query", String.valueOf(exchange.getRequestURI().getQuery()));
            seen.put("api-key", String.valueOf(exchange.getRequestHeaders().getFirst("api-key")));
            seen.put("body", body);
            boolean stream = body.contains("\"stream\":true");
            byte[] out = (stream
                    ? "data: {\"id\":\"s\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Bon\"},\"finish_reason\":null}]}\n\n"
                      + "data: {\"id\":\"s\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"jour\"},\"finish_reason\":\"stop\"}]}\n\n"
                      + "data: [DONE]\n\n"
                    : "{\"id\":\"c\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"Mistral-Large-2411\","
                      + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"Bonjour\"},\"finish_reason\":\"stop\"}],"
                      + "\"usage\":{\"prompt_tokens\":2,\"completion_tokens\":1,\"total_tokens\":3}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", stream ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private AzureAiProvider provider() {
        SecretProvider secrets = key -> Optional.of("stub-key").filter(k -> key.equals("provider.azure-ai.api-key"));
        return new AzureAiProvider(secrets, "http://127.0.0.1:" + server.getAddress().getPort() + "/models", null,
                org.springframework.web.client.RestClient.builder());
    }

    @Test
    void aChatReachesTheStubAsAzureWouldSeeIt() {
        ChatResponse response = provider().chat(ChatRequest.builder().model("azure-ai/Mistral-Large-2411")
                .messages(List.of(MultimodalMessage.user("hello"))).build());

        assertThat(response.getChoices().get(0).getMessage().textContent()).isEqualTo("Bonjour");
        assertThat(seen.get("query")).isEqualTo("api-version=2024-05-01-preview");
        assertThat(seen.get("api-key")).isEqualTo("stub-key");
        assertThat(seen.get("body")).contains("\"model\":\"Mistral-Large-2411\"").doesNotContain("azure-ai/");
    }

    @Test
    void aStreamIsReadOffTheSocket() {
        List<SseChunk> chunks = new ArrayList<>();
        provider().streamChat(ChatRequest.builder().model("azure-ai/Mistral-Large-2411").stream(true)
                .messages(List.of(MultimodalMessage.user("hello"))).build()).forEachRemaining(chunks::add);

        assertThat(chunks).extracting(SseChunk::getDelta).contains("Bon", "jour");
    }
}
