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
package com.dvarahq.providers.ernie;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.EmbeddingRequest;
import com.dvarahq.core.model.EmbeddingResponse;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.ReleasableUpstream;
import com.dvarahq.core.model.ResponseFormat;
import com.dvarahq.core.model.SseChunk;
import com.dvarahq.core.provider.ModelInfo;
import com.dvarahq.core.provider.ProviderCapabilities;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.providers.openai.AbstractOpenAiCompatibleProvider;
import com.dvarahq.providers.support.CredentialInterceptor;
import com.dvarahq.providers.support.ProviderErrors;
import com.dvarahq.providers.support.StreamTransport;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Baidu's ERNIE models on Qianfan.
 *
 * <p>Two ways in:
 * <ul>
 *   <li><b>{@code api-key}</b> (the default): Qianfan's OpenAI-compatible API at
 *       {@code https://qianfan.baidubce.com/v2}, with {@code Authorization: Bearer <API Key>}. The key does not
 *       expire. An optional {@code appid} header names the application the key may use. Chat, streaming with
 *       usage, tool calls and embeddings come from the OpenAI-compatible base.</li>
 *   <li><b>{@code access-token}</b>: the older ERNIE API at {@code https://aip.baidubce.com}. A client id and
 *       client secret are exchanged for an access token ({@link ErnieAccessTokens}), sent as the
 *       {@code access_token} query parameter on {@code /rpc/2.0/ai_custom/v1/wenxinworkshop/chat/<endpoint>}. This
 *       API has its own body; this provider sends text chat and streaming on it, and refuses tools, images and
 *       response formats.</li>
 * </ul>
 *
 * <p>Models route here by the {@code ernie} prefix. Embedding models ({@code embedding-v1}, {@code bge-*},
 * {@code tao-*}) are served in the {@code api-key} mode only.
 */
public class ErnieProvider extends AbstractOpenAiCompatibleProvider {

    /** The usual endpoint for each mode. */
    public static final String V2_BASE_URL = "https://qianfan.baidubce.com/v2";
    public static final String V1_BASE_URL = "https://aip.baidubce.com";

    static final String V1_CHAT_PATH = "/rpc/2.0/ai_custom/v1/wenxinworkshop/chat/{endpoint}";

    /**
     * Older-API endpoint names that differ from the model's own name. Any other model is asked for by its name,
     * lower-cased.
     */
    static final Map<String, String> V1_ENDPOINTS = Map.of(
            "ernie-4.0-8k", "completions_pro",
            "ernie-3.5-8k", "completions");

    /** Older-API error codes that mean the access token is invalid or expired. */
    private static final java.util.Set<Integer> TOKEN_ERRORS = java.util.Set.of(110, 111);

    /** How the provider signs in. */
    public enum Auth {
        API_KEY, ACCESS_TOKEN;

        /** {@code api-key} or {@code access-token}; blank means {@code api-key}. */
        public static Auth parse(String value) {
            if (value == null || value.isBlank()) {
                return API_KEY;
            }
            try {
                return valueOf(value.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("ERNIE: unknown auth '" + value + "'; use api-key or access-token");
            }
        }
    }

    private final ErnieAccessTokens tokens;

    /** The {@code api-key} mode: Qianfan's OpenAI-compatible API. {@code appId} may be blank. */
    public ErnieProvider(SecretProvider secretProvider, String baseUrl, String appId, RestClient.Builder builder) {
        super("ernie", withAppId(builder.baseUrl(baseUrl), appId)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider.ernie.api-key",
                        "Authorization", key -> "Bearer " + key))
                .build());
        this.tokens = null;
    }

    public ErnieProvider(SecretProvider secretProvider, String baseUrl) {
        this(secretProvider, baseUrl, null, RestClient.builder());
    }

    /** The {@code access-token} mode: the older ERNIE API, signed in with {@code tokens}. */
    public ErnieProvider(ErnieAccessTokens tokens, String baseUrl, RestClient.Builder builder) {
        super("ernie", builder.baseUrl(baseUrl).build());
        this.tokens = tokens;
    }

    /** Package-private constructor for unit tests: the {@code api-key} mode on a pre-configured client. */
    ErnieProvider(RestClient restClient) {
        super("ernie", restClient);
        this.tokens = null;
    }

    /** Package-private constructor for unit tests: the {@code access-token} mode on a pre-configured client. */
    ErnieProvider(RestClient restClient, ErnieAccessTokens tokens) {
        super("ernie", restClient);
        this.tokens = tokens;
    }

    private static RestClient.Builder withAppId(RestClient.Builder builder, String appId) {
        return appId == null || appId.isBlank() ? builder : builder.defaultHeader("appid", appId.trim());
    }

    /** The mode this provider was built in. */
    public Auth auth() {
        return tokens == null ? Auth.API_KEY : Auth.ACCESS_TOKEN;
    }

    @Override
    protected String upstreamLabel() {
        return "ERNIE";
    }

    @Override
    public ProviderCapabilities capabilities() {
        boolean tools = tokens == null;
        return new ProviderCapabilities(
                /* streaming */ true,
                /* vision */ false,
                /* tool calls */ tools,
                /* structured outputs */ false,
                /* json mode */ false,
                /* batch */ false,
                /* streamed tool calls */ tools,
                /* max context */ 128_000);
    }

    @Override
    protected List<String> modelPrefixes() {
        return List.of("ernie");
    }

    @Override
    public List<ModelInfo> listModels() {
        return tokens == null ? listOaiCompatModels("baidu") : List.of();
    }

    // -------------------------------------------------------------------------
    // Embeddings (api-key mode)
    // -------------------------------------------------------------------------

    @Override
    public boolean supportsEmbedding(String model) {
        if (tokens != null || model == null) return false;
        String m = model.toLowerCase(Locale.ROOT);
        return m.startsWith("embedding-") || m.startsWith("bge-") || m.startsWith("tao-");
    }

    @Override
    public EmbeddingResponse embed(EmbeddingRequest request) {
        if (tokens != null) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY",
                    "ERNIE's access-token mode has no embeddings; use the api-key mode");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", request.getModel());
        body.put("input", request.getInput());
        if (request.getUser() != null) body.put("user", request.getUser());

        JsonNode answer = restClient.post()
                .uri("/embeddings")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal("ERNIE", res, "ERNIE embedding error");
                })
                .body(JsonNode.class);
        if (answer == null) {
            throw new GatewayException("PROVIDER_ERROR", "ERNIE embedding returned no body");
        }
        List<EmbeddingResponse.EmbeddingData> data = new ArrayList<>();
        for (JsonNode d : answer.path("data")) {
            List<Double> vector = new ArrayList<>();
            d.path("embedding").forEach(v -> vector.add(v.asDouble()));
            data.add(EmbeddingResponse.EmbeddingData.builder()
                    .object("embedding")
                    .index(d.path("index").asInt(data.size()))
                    .embedding(vector)
                    .build());
        }
        JsonNode usage = answer.path("usage");
        return EmbeddingResponse.builder()
                .object("list")
                .model(answer.path("model").asText(request.getModel()))
                .data(data)
                .usage(EmbeddingResponse.Usage.builder()
                        .promptTokens(usage.path("prompt_tokens").asInt(0))
                        .totalTokens(usage.path("total_tokens").asInt(0))
                        .build())
                .build();
    }

    // -------------------------------------------------------------------------
    // Chat: the older API in access-token mode
    // -------------------------------------------------------------------------

    @Override
    public ChatResponse chat(ChatRequest request) {
        if (tokens == null) {
            return super.chat(request);
        }
        Map<String, Object> body = v1Body(request);
        JsonNode answer = v1Call(request, body);
        return v1Response(answer, request.getModel());
    }

    @Override
    public Iterator<SseChunk> streamChat(ChatRequest request) {
        if (tokens == null) {
            return super.streamChat(request);
        }
        Map<String, Object> body = v1Body(request);
        body.put("stream", true);
        ErnieAccessTokens.AccessToken token = tokens.token();
        return restClient.post()
                .uri(u -> u.path(V1_CHAT_PATH).queryParam("access_token", token.value()).build(v1Endpoint(request)))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange((req, res) -> {
                    if (res.getStatusCode().isError()) {
                        throw ProviderErrors.refusal("ERNIE", res, "ERNIE streaming error");
                    }
                    java.io.InputStream responseBody = res.getBody();
                    BufferedReader reader = new BufferedReader(new InputStreamReader(responseBody, StandardCharsets.UTF_8));
                    return new V1StreamIterator(() -> StreamTransport.release(res, responseBody), reader,
                            request.getModel(), () -> tokens.invalidate(token));
                }, false);
    }

    /** One call to the older API, retried once with a new token when the kept one was refused. */
    private JsonNode v1Call(ChatRequest request, Map<String, Object> body) {
        for (int attempt = 0; ; attempt++) {
            ErnieAccessTokens.AccessToken token = tokens.token();
            JsonNode answer = restClient.post()
                    .uri(u -> u.path(V1_CHAT_PATH).queryParam("access_token", token.value()).build(v1Endpoint(request)))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .onStatus(status -> status.isError(), (req, res) -> {
                        throw ProviderErrors.refusal("ERNIE", res, "ERNIE API error");
                    })
                    .body(JsonNode.class);
            if (answer == null) {
                throw new GatewayException("PROVIDER_ERROR", "ERNIE returned no body");
            }
            int code = answer.path("error_code").asInt(0);
            if (code == 0) {
                return answer;
            }
            if (TOKEN_ERRORS.contains(code)) {
                tokens.invalidate(token);
                if (attempt == 0) continue;
            }
            throw v1Error(code, answer.path("error_msg").asText(""));
        }
    }

    /** The older API answers errors with HTTP 200 and an {@code error_code}; this gives them their meaning. */
    static GatewayException v1Error(int code, String message) {
        int status;
        if (TOKEN_ERRORS.contains(code) || code == 6 || code == 14 || code == 100) {
            status = 401;
        } else if (code == 4 || code == 17 || code == 18 || code == 336501 || code == 336502) {
            status = 429;
        } else if (code >= 336000 && code < 336100) {
            status = 400;
        } else {
            status = 502;
        }
        String text = message == null || message.isBlank() ? "no message" : message;
        if (text.length() > 300) text = text.substring(0, 300);
        return GatewayException.upstream(status, "ERNIE API error " + code + ": " + text);
    }

    /** The endpoint name the older API takes for this model. */
    static String v1Endpoint(ChatRequest request) {
        String model = request.getModel() == null ? "" : request.getModel().trim().toLowerCase(Locale.ROOT);
        if (model.startsWith("ernie/")) model = model.substring("ernie/".length());
        return V1_ENDPOINTS.getOrDefault(model, model);
    }

    /** The older API's body: user and assistant turns as text, system messages joined into {@code system}. */
    static Map<String, Object> v1Body(ChatRequest request) {
        if (request.getTools() != null && !request.getTools().isEmpty()) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY",
                    "ERNIE's access-token mode takes no tools; use the api-key mode");
        }
        ResponseFormat format = request.getResponseFormat();
        if (format != null && !(format instanceof ResponseFormat.Text)) {
            throw new GatewayException("UNSUPPORTED_RESPONSE_FORMAT",
                    "ERNIE's access-token mode does not support response_format. Supported formats: [text]");
        }
        StringBuilder system = new StringBuilder();
        List<Map<String, Object>> messages = new ArrayList<>();
        for (MultimodalMessage m : request.getMessages()) {
            String role = m.getRole() == null ? "" : m.getRole();
            String text = text(m);
            switch (role) {
                case "system", "developer" -> {
                    if (!system.isEmpty()) system.append("\n\n");
                    system.append(text);
                }
                case "user", "assistant" -> {
                    Map<String, Object> msg = new LinkedHashMap<>();
                    msg.put("role", role);
                    msg.put("content", text);
                    messages.add(msg);
                }
                default -> throw new GatewayException("UNSUPPORTED_CAPABILITY",
                        "ERNIE's access-token mode takes only system, user and assistant messages, not '" + role + "'");
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("messages", messages);
        if (!system.isEmpty()) body.put("system", system.toString());
        if (request.getTemperature() != null) body.put("temperature", request.getTemperature());
        if (request.getTopP() != null) body.put("top_p", request.getTopP());
        if (request.getMaxTokens() != null) body.put("max_output_tokens", request.getMaxTokens());
        if (request.getStop() != null && !request.getStop().isEmpty()) body.put("stop", request.getStop());
        if (request.getUser() != null) body.put("user_id", request.getUser());
        return body;
    }

    private static String text(MultimodalMessage m) {
        if (m.getContent() == null) return "";
        StringBuilder out = new StringBuilder();
        for (ContentBlock block : m.getContent()) {
            if (block instanceof ContentBlock.TextBlock t) {
                out.append(t.text());
            } else if (block instanceof ContentBlock.ImageBlock) {
                throw new GatewayException("UNSUPPORTED_CAPABILITY",
                        "ERNIE's access-token mode takes no images; use the api-key mode");
            }
        }
        return out.toString();
    }

    static ChatResponse v1Response(JsonNode answer, String model) {
        MultimodalMessage message = MultimodalMessage.builder()
                .role("assistant")
                .content(List.of(new ContentBlock.TextBlock(answer.path("result").asText(""))))
                .build();
        ChatResponse.Choice choice = ChatResponse.Choice.builder()
                .index(0)
                .message(message)
                .finishReason(finishReason(answer))
                .build();
        return ChatResponse.builder()
                .id(answer.path("id").asText(null))
                .object("chat.completion")
                .created(answer.path("created").asLong(0))
                .model(model == null ? "" : model)
                .choices(List.of(choice))
                .usage(usage(answer.path("usage")))
                .build();
    }

    /** {@code normal} and {@code stop} are a finished answer; a cut-off answer says {@code length}. */
    static String finishReason(JsonNode answer) {
        String reason = answer.path("finish_reason").asText("");
        if (answer.path("is_truncated").asBoolean(false)) return "length";
        return switch (reason) {
            case "", "normal", "stop" -> "stop";
            case "length" -> "length";
            case "content_filter" -> "content_filter";
            case "function_call" -> "tool_calls";
            default -> reason;
        };
    }

    /** Null when the answer carries no usage, so a missing block is not read as a call that cost nothing. */
    static ChatResponse.Usage usage(JsonNode usage) {
        if (usage == null || usage.isMissingNode() || usage.isNull()) return null;
        int prompt = usage.path("prompt_tokens").asInt(0);
        int completion = usage.path("completion_tokens").asInt(0);
        int total = usage.path("total_tokens").asInt(prompt + completion);
        return ChatResponse.Usage.builder()
                .promptTokens(prompt)
                .completionTokens(completion)
                .totalTokens(total)
                .build();
    }

    // -------------------------------------------------------------------------
    // The older API's stream
    // -------------------------------------------------------------------------

    /**
     * Reads {@code data: {...}} lines, each with a {@code result} fragment; the last one says {@code is_end} and
     * carries the usage. An error arrives as a plain JSON line with an {@code error_code}.
     */
    static class V1StreamIterator implements Iterator<SseChunk>, AutoCloseable, ReleasableUpstream {

        private final BufferedReader reader;
        private final AutoCloseable transport;
        private final String model;
        private final Runnable tokenRefused;
        private SseChunk next;
        private boolean done;

        V1StreamIterator(AutoCloseable transport, BufferedReader reader, String model, Runnable tokenRefused) {
            this.transport = transport;
            this.reader = reader;
            this.model = model;
            this.tokenRefused = tokenRefused;
        }

        @Override
        public boolean hasNext() {
            if (next != null) return true;
            if (done) return false;
            next = advance();
            return next != null;
        }

        @Override
        public SseChunk next() {
            if (!hasNext()) throw new NoSuchElementException();
            SseChunk result = next;
            next = null;
            return result;
        }

        private SseChunk advance() {
            try {
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith(":")) continue;
                    String data;
                    if (line.startsWith("data:")) {
                        data = line.substring(5).trim();
                    } else if (line.startsWith("{")) {
                        data = line;
                    } else {
                        continue;
                    }
                    if ("[DONE]".equals(data)) break;
                    JsonNode event = JsonMapper.instance().readTree(data);
                    int code = event.path("error_code").asInt(0);
                    if (code != 0) {
                        done = true;
                        closeReader();
                        if (TOKEN_ERRORS.contains(code)) tokenRefused.run();
                        throw v1Error(code, event.path("error_msg").asText(""));
                    }
                    boolean end = event.path("is_end").asBoolean(false);
                    if (end) {
                        done = true;
                        closeReader();
                        String text = event.path("result").asText("");
                        return SseChunk.builder()
                                .id(event.path("id").asText(null))
                                .model(model)
                                .delta(text.isEmpty() ? null : text)
                                .finishReason(finishReason(event))
                                .usage(usage(event.path("usage")))
                                .done(true)
                                .build();
                    }
                    return SseChunk.builder()
                            .id(event.path("id").asText(null))
                            .model(model)
                            .delta(event.path("result").asText(""))
                            .done(false)
                            .build();
                }
                done = true;
                closeReader();
                throw new GatewayException("PROVIDER_ERROR",
                        "ERNIE stream ended before is_end; the answer is incomplete");
            } catch (IOException e) {
                done = true;
                closeReader();
                throw new GatewayException("PROVIDER_ERROR", "Error reading ERNIE stream: " + e.getMessage(), e);
            }
        }

        /** Close the body stream, not the reader: a read parked in readLine() holds the reader's lock. */
        @Override
        public void releaseTransport() {
            try { transport.close(); } catch (Exception ignored) { }
        }

        @Override
        public void close() { closeReader(); }

        private void closeReader() {
            try { reader.close(); } catch (IOException ignored) { }
        }
    }
}
