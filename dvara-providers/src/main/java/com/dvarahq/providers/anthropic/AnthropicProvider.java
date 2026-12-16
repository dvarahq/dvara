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
package com.dvarahq.providers.anthropic;

import com.dvarahq.providers.support.ProviderErrors;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.AnthropicEvent;
import com.dvarahq.core.model.AnthropicMessagesBody;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.ToolDefinition;
import com.dvarahq.core.model.ResponseFormat;
import com.dvarahq.core.model.ReleasableUpstream;
import com.dvarahq.providers.support.StreamTransport;
import com.dvarahq.core.model.SseChunk;
import com.dvarahq.core.model.ThinkingDelta;
import com.dvarahq.core.model.ToolCallDelta;
import com.dvarahq.core.provider.AbstractLlmProvider;
import com.dvarahq.core.provider.ProviderCapabilities;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.providers.support.CredentialInterceptor;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.dvarahq.core.util.JsonMapper;
import lombok.Data;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.OptionalInt;
import java.util.stream.Collectors;

public class AnthropicProvider extends AbstractLlmProvider {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AnthropicProvider.class);
    /** The API version the provider spoke until 1.12.0; still what a caller on it gets for its own body. */
    static final String VERSION_2023_06_01 = "2023-06-01";
    /**
     * The current API version, and the default for the provider's own translations. It refuses {@code temperature},
     * {@code top_p} and {@code top_k}, so a translation leaves them out and says so ({@link #NOT_APPLIED_HEADER}).
     */
    static final String VERSION_2026_10_21 = "2026-10-21";
    static final String DEFAULT_API_VERSION = VERSION_2026_10_21;
    /** Names the caller's sampling parameters Anthropic was not sent, under {@value #VERSION_2026_10_21}. */
    static final String NOT_APPLIED_HEADER = "X-Gateway-Params-Not-Applied";
    private static final int    DEFAULT_MAX_TOKENS = 1024;
    private static final String JSON_SYSTEM_SUFFIX = "\n\nRespond with valid JSON only. Do not include any text outside the JSON object.";
    private static final String STRUCTURED_OUTPUT_TOOL = "structured_output";
    static final String DEFAULT_BASE_URL = "https://api.anthropic.com";
    /** The fields Anthropic's token count takes; it refuses the others a message request carries. */
    private static final List<String> COUNT_FIELDS =
            List.of("model", "messages", "system", "tools", "tool_choice", "thinking", "mcp_servers");

    private final RestClient restClient;
    private final String apiVersion;
    /** Whether every body this provider builds marks its stable prefix for Anthropic's prompt cache. */
    private boolean promptCacheMarker;
    /** Where batch input files wait for their batch; null when none is set, and then batches are not served. */
    private com.dvarahq.core.batch.BatchInputFileStore batchInputFiles;

    /**
     * Marks the stable start of every body this provider builds (system prompt and tools) with
     * {@code cache_control}, from {@code dvara.llm-gateway.providers.anthropic.prompt-cache-marker}. A request can
     * also ask for it ({@link ChatRequest#getPromptCacheMarker()}), which only the gateway sets.
     */
    public void setPromptCacheMarker(boolean promptCacheMarker) {
        this.promptCacheMarker = promptCacheMarker;
    }

    /**
     * Serves the OpenAI Batch API on Anthropic's Message Batches API, keeping each uploaded input file in this store
     * until its batch is created. With no store, batches are not served.
     */
    public void setBatchInputFileStore(com.dvarahq.core.batch.BatchInputFileStore batchInputFiles) {
        this.batchInputFiles = batchInputFiles;
    }

    public AnthropicProvider(SecretProvider secretProvider, RestClient.Builder builder) {
        this(secretProvider, DEFAULT_BASE_URL, builder);
    }

    /** @param baseUrl Anthropic's API, or another endpoint that speaks it; null or blank for Anthropic's own. */
    public AnthropicProvider(SecretProvider secretProvider, String baseUrl, RestClient.Builder builder) {
        this(secretProvider, baseUrl, builder, null);
    }

    /**
     * @param apiVersion the {@code anthropic-version} for the provider's own translations: {@value #VERSION_2026_10_21}
     *                   (null or blank) or {@value #VERSION_2023_06_01}
     * @throws IllegalArgumentException for another version
     */
    public AnthropicProvider(SecretProvider secretProvider, String baseUrl, RestClient.Builder builder,
                             String apiVersion) {
        super("anthropic");
        this.apiVersion = apiVersion(apiVersion);
        this.restClient = builder
                .baseUrl(baseUrl == null || baseUrl.isBlank() ? DEFAULT_BASE_URL : baseUrl)
                .defaultHeader("anthropic-version", this.apiVersion)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider.anthropic.api-key",
                        "x-api-key", java.util.function.Function.identity()))
                .build();
    }

    public AnthropicProvider(SecretProvider secretProvider) {
        this(secretProvider, RestClient.builder());
    }

    /** Package-private constructor for unit tests. Accepts a pre-configured {@link RestClient}. */
    AnthropicProvider(RestClient restClient) {
        this(restClient, null);
    }

    /** Package-private constructor for unit tests, with an API version. */
    AnthropicProvider(RestClient restClient, String apiVersion) {
        this("anthropic", restClient, apiVersion);
    }

    /**
     * For a provider that speaks Anthropic's Messages API at another endpoint, under its own name. It overrides
     * {@link #messagesPath}, {@link #authorize} and the body hooks to say where a call goes and how it is sent.
     */
    protected AnthropicProvider(String name, RestClient restClient, String apiVersion) {
        super(name);
        this.apiVersion = apiVersion(apiVersion);
        this.restClient = restClient;
    }

    private static String apiVersion(String configured) {
        if (configured == null || configured.isBlank()) {
            return DEFAULT_API_VERSION;
        }
        String version = configured.trim();
        if (!VERSION_2026_10_21.equals(version) && !VERSION_2023_06_01.equals(version)) {
            throw new IllegalArgumentException("dvara.llm-gateway.providers.anthropic.api-version must be "
                    + VERSION_2026_10_21 + " or " + VERSION_2023_06_01 + ", not " + version);
        }
        return version;
    }

    /** The version this provider's own translations are sent with. */
    String apiVersion() {
        return apiVersion;
    }

    /**
     * The version a request goes upstream with: a Messages API caller's own version with its own body, so what the
     * body may carry and what Anthropic accepts agree; otherwise the provider's.
     */
    private String version(ChatRequest request) {
        if (passthrough(request) != null && request.getAnthropic().version() != null) {
            return request.getAnthropic().version();
        }
        return apiVersion;
    }

    /** The headers every call sends on: the version and the caller's {@code anthropic-beta}. */
    private void headers(HttpHeaders headers, ChatRequest request) {
        versionHeader(headers, version(request));
        beta(headers, request);
        authorize(headers);
    }

    /** Sends the API version as Anthropic's API takes it, in the {@code anthropic-version} header. */
    protected void versionHeader(HttpHeaders headers, String version) {
        headers.set("anthropic-version", version);
    }

    /** Adds what authorises a call. Anthropic's key is added by the client's interceptor, so nothing here. */
    protected void authorize(HttpHeaders headers) {
    }

    /** The path a message request goes to, streamed or not, as a template for {@link #messagesPathVariables}. */
    protected String messagesPath(ChatRequest request, boolean stream) {
        return "/v1/messages";
    }

    /** The values for the variables in {@link #messagesPath}. */
    protected Object[] messagesPathVariables(ChatRequest request) {
        return new Object[0];
    }

    /** The body the provider built, as it goes upstream. */
    protected Map<String, Object> upstreamBody(Map<String, Object> body) {
        return body;
    }

    /** A caller's own body, as it goes upstream. */
    protected String upstreamJson(String json) {
        return json;
    }

    /** The provider's name in an error message. */
    protected String label() {
        return "Anthropic";
    }

    /**
     * The caller's sampling parameters a translation leaves out under {@value #VERSION_2026_10_21}, which refuses them
     * even at their defaults; empty under {@value #VERSION_2023_06_01} and for a caller's own body.
     */
    List<String> notApplied(ChatRequest request) {
        if (!VERSION_2026_10_21.equals(apiVersion) || passthrough(request) != null) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        if (request.getTemperature() != null) names.add("temperature");
        if (request.getTopP() != null) names.add("top_p");
        return names;
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        AnthropicMessagesBody passthrough = passthrough(request);
        if (passthrough != null) {
            return chatAsSent(request, passthrough);
        }
        Map<String, Object> body = buildBody(request);

        AnthropicResponse ar = restClient.post()
                .uri(messagesPath(request, false), messagesPathVariables(request))
                .contentType(MediaType.APPLICATION_JSON)
                .headers(h -> headers(h, request))
                .body(upstreamBody(body))
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(label(), res, label() + " API error");
                })
                .body(AnthropicResponse.class);

        return withNotApplied(mapToInternal(ar, request.getModel(), request.getResponseFormat()), request);
    }

    /** The response with {@link #NOT_APPLIED_HEADER} added when a translation left sampling parameters out. */
    private ChatResponse withNotApplied(ChatResponse response, ChatRequest request) {
        List<String> left = notApplied(request);
        if (response == null || left.isEmpty()) {
            return response;
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (response.getGatewayHeaders() != null) {
            headers.putAll(response.getGatewayHeaders());
        }
        headers.put(NOT_APPLIED_HEADER, String.join(", ", left));
        return response.toBuilder().gatewayHeaders(headers).build();
    }

    /** The Messages API body a caller sent, when this request has one to send on as it came; else null. */
    private static AnthropicMessagesBody passthrough(ChatRequest request) {
        return request.getAnthropic() == null ? null : request.getAnthropic().body();
    }

    /**
     * A Messages API request sent on as the caller sent it, with only the governed edits, and Anthropic's
     * response kept as it came for the caller. The response read here, block for block, is what the gateway's
     * output checks govern.
     */
    private ChatResponse chatAsSent(ChatRequest request, AnthropicMessagesBody passthrough) {
        String sent = passthrough.governedJson(request);
        String answer = restClient.post()
                .uri(messagesPath(request, false), messagesPathVariables(request))
                .contentType(MediaType.APPLICATION_JSON)
                .headers(h -> headers(h, request))
                .body(upstreamJson(sent))
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(label(), res, label() + " API error");
                })
                .body(String.class);
        ObjectNode response = AnthropicMessagesBody.parseResponse(answer);
        MultimodalMessage message = AnthropicMessagesBody.responseMessage(response, new LinkedHashMap<>());
        String stop = response.path("stop_reason").asText(null);
        ChatResponse out = ChatResponse.builder()
                .id(response.path("id").asText(null))
                .object("chat.completion")
                .created(Instant.now().getEpochSecond())
                .model(request.getModel())
                .choices(List.of(ChatResponse.Choice.builder()
                        .index(0)
                        .message(message)
                        .finishReason("tool_use".equals(stop) ? "tool_calls" : ("end_turn".equals(stop) ? "stop" : stop))
                        .build()))
                .usage(usage(response.get("usage")))
                .build();
        passthrough.upstreamResponse(response);
        return out;
    }

    // -------------------------------------------------------------------------
    // Streaming
    // -------------------------------------------------------------------------

    @Override
    public Iterator<SseChunk> streamChat(ChatRequest request) {
        AnthropicMessagesBody passthrough = passthrough(request);
        Object body;
        if (passthrough != null) {
            body = upstreamJson(passthrough.governedJson(request));
        } else {
            Map<String, Object> built = buildBody(request);
            built.put("stream", true);
            body = upstreamBody(built);
        }

        boolean jsonSchemaMode = request.getResponseFormat() instanceof ResponseFormat.JsonSchema;

        return restClient.post()
                .uri(messagesPath(request, true), messagesPathVariables(request))
                .contentType(MediaType.APPLICATION_JSON)
                .headers(h -> headers(h, request))
                .body(body)
                .exchange((req, res) -> {
                    if (res.getStatusCode().isError()) {
                        throw ProviderErrors.refusal(label(), res, label() + " streaming error");
                    }
                    // The body stream is the transport handle, released through StreamTransport:
                    // ClientHttpResponse.close() drains the body first and would wait for a stalled server, and
                    // what returns a parked read differs per HTTP client; StreamTransport knows both.
                    java.io.InputStream responseBody = res.getBody();
                    BufferedReader reader = new BufferedReader(new InputStreamReader(responseBody, StandardCharsets.UTF_8));
                    return new AnthropicSseIterator(() -> StreamTransport.release(res, responseBody), reader,
                            request.getModel(), jsonSchemaMode, passthrough != null);
                }, false);
    }

    @Override
    public boolean canDisableParallelToolCalls() {
        return true;
    }

    @Override
    public boolean takesImagesInToolResults() {
        return true;
    }

    @Override
    public boolean speaksAnthropicMessages() {
        return true;
    }

    /**
     * Anthropic's own count of the request's input tokens ({@code POST /v1/messages/count_tokens}). No model
     * runs and nothing is billed. The body is the message request's, less the fields the count refuses.
     */
    @Override
    public OptionalInt countInputTokens(ChatRequest request) {
        AnthropicMessagesBody passthrough = passthrough(request);
        Object body;
        if (passthrough != null) {
            body = passthrough.governedJson(request, COUNT_FIELDS);
        } else {
            Map<String, Object> full = buildBody(request);
            Map<String, Object> fields = new LinkedHashMap<>();
            for (String field : COUNT_FIELDS) {
                if (full.containsKey(field)) {
                    fields.put(field, full.get(field));
                }
            }
            body = fields;
        }
        Map<?, ?> answer = restClient.post()
                .uri("/v1/messages/count_tokens")
                .contentType(MediaType.APPLICATION_JSON)
                .headers(h -> headers(h, request))
                .body(body)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal("Anthropic", res, "Anthropic token count error");
                })
                .body(Map.class);
        if (answer == null || !(answer.get("input_tokens") instanceof Number tokens)) {
            return OptionalInt.empty();
        }
        return OptionalInt.of(tokens.intValue());
    }

    /** The caller's {@code anthropic-beta} header, sent on as it came. */
    private static void beta(HttpHeaders headers, ChatRequest request) {
        if (request.getAnthropic() != null && request.getAnthropic().beta() != null) {
            headers.set("anthropic-beta", request.getAnthropic().beta());
        }
    }

    // -------------------------------------------------------------------------
    // Shared body builder
    // -------------------------------------------------------------------------

    private Map<String, Object> buildBody(ChatRequest request) {
        List<Map<String, Object>> messages = new ArrayList<>();
        // Anthropic takes one system prompt, so every system message goes into it, in the order sent, with a
        // blank line between them.
        List<String> systemParts = new ArrayList<>();

        for (MultimodalMessage msg : request.getMessages()) {
            if ("system".equals(msg.getRole())) {
                systemParts.add(extractText(msg));
            } else {
                messages.add(buildAnthropicMessage(msg));
            }
        }
        String systemPrompt = systemParts.isEmpty() ? null : String.join("\n\n", systemParts);

        ResponseFormat format = request.getResponseFormat();

        // For json_object mode, append instruction to system prompt
        if (format instanceof ResponseFormat.JsonObject) {
            systemPrompt = (systemPrompt != null ? systemPrompt : "") + JSON_SYSTEM_SUFFIX;
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", request.getModel());
        body.put("max_tokens", request.getMaxTokens() != null ? request.getMaxTokens() : DEFAULT_MAX_TOKENS);
        if (systemPrompt != null)         body.put("system",      systemPrompt);
        body.put("messages", messages);
        if (VERSION_2026_10_21.equals(apiVersion)) {
            // 2026-10-21 refuses the sampling parameters, even at their defaults; notApplied() names what was left
            // out, and the response says so.
            if (request.getTemperature() != null || request.getTopP() != null) {
                log.debug("anthropic-version {} takes no sampling parameters; {} left out", apiVersion,
                        notApplied(request));
            }
        } else {
            if (request.getTemperature() != null) body.put("temperature", request.getTemperature());
            // Anthropic's current models refuse temperature and top_p together. A request translated from
            // another API (Gemini CLI always sends both) keeps temperature, the setting clients tune.
            if (request.getTopP() != null && request.getTemperature() == null) {
                body.put("top_p", request.getTopP());
            } else if (request.getTopP() != null) {
                log.debug("Anthropic takes temperature or top_p, not both; top_p {} is left out", request.getTopP());
            }
        }
        if (request.getStop()        != null) body.put("stop_sequences", request.getStop());
        // Anthropic's end-user id lives in metadata.user_id.
        if (request.getUser()        != null) body.put("metadata", Map.of("user_id", request.getUser()));
        if (request.getSeed() != null) {
            // The Messages API has no seed; serving the call without it would drop what was asked.
            throw new GatewayException("UNSUPPORTED_CAPABILITY",
                    "seed is not supported by Anthropic; remove it or route to a provider that accepts one");
        }

        // Relay function-calling tools in the Anthropic shape ({name, description, input_schema}).
        // The structured-output tool for json_schema mode goes into the same tools array.
        List<Map<String, Object>> tools = new ArrayList<>();
        if (request.getTools() != null) {
            for (ToolDefinition t : request.getTools()) {
                Map<String, Object> tool = new LinkedHashMap<>();
                tool.put("name", t.getName());
                if (t.getDescription() != null) tool.put("description", t.getDescription());
                tool.put("input_schema", t.getParameters() != null ? t.getParameters()
                        : Map.of("type", "object"));
                tools.add(tool);
            }
        }

        // For json_schema mode, rewrite to a forced structured-output tool-use.
        if (format instanceof ResponseFormat.JsonSchema js) {
            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("name", STRUCTURED_OUTPUT_TOOL);
            tool.put("description", "Respond with structured output matching the provided schema.");
            tool.put("input_schema", js.schema());
            tools.add(tool);
            body.put("tool_choice", Map.of("type", "tool", "name", STRUCTURED_OUTPUT_TOOL));
        } else if (request.getToolChoice() != null) {
            body.put("tool_choice", mapToolChoice(request.getToolChoice()));
        }
        if (Boolean.FALSE.equals(request.getParallelToolCalls()) && request.getTools() != null
                && !request.getTools().isEmpty() && !(format instanceof ResponseFormat.JsonSchema)) {
            // At most one tool call per turn: Anthropic's flag lives on tool_choice.
            @SuppressWarnings("unchecked")
            Map<String, Object> choice = new LinkedHashMap<>(body.get("tool_choice") instanceof Map<?, ?> m
                    ? (Map<String, Object>) m : Map.of("type", "auto"));
            choice.put("disable_parallel_tool_use", true);
            body.put("tool_choice", choice);
        }

        if (!tools.isEmpty()) body.put("tools", tools);
        if (promptCacheMarker || Boolean.TRUE.equals(request.getPromptCacheMarker())) {
            markCachePrefix(body, systemPrompt, tools);
        }

        thinkFor(request, body);

        // What a Messages API caller sent that the gateway does not model goes on as it came. The fields
        // set above are the gateway's, so none of these can replace one.
        if (request.getAnthropic() != null) {
            if (request.getAnthropic().thinking() != null) {
                body.put("thinking", request.getAnthropic().thinking());
            }
            request.getAnthropic().fields().forEach(body::putIfAbsent);
        }

        return body;
    }

    /**
     * Marks the end of the stable prefix for Anthropic's prompt cache. Anthropic caches tools, then system, in that
     * order, so one breakpoint on the system prompt covers both; with no system prompt it goes on the last tool. The
     * system prompt is sent as one text block instead of a string, which Anthropic reads as the same text. Nothing
     * else changes: the same text in the same order.
     */
    private static void markCachePrefix(Map<String, Object> body, String systemPrompt,
                                        List<Map<String, Object>> tools) {
        Map<String, Object> ephemeral = Map.of("type", "ephemeral");
        if (systemPrompt != null) {
            Map<String, Object> block = new LinkedHashMap<>();
            block.put("type", "text");
            block.put("text", systemPrompt);
            block.put("cache_control", ephemeral);
            body.put("system", List.of(block));
        } else if (!tools.isEmpty()) {
            tools.get(tools.size() - 1).put("cache_control", ephemeral);
        }
    }

    /**
     * Builds one Anthropic message, translating the internal tool shapes:
     * a {@code tool}-role result becomes a {@code user} message with a
     * {@code tool_result} block; an assistant message carrying tool calls becomes
     * text (if any) plus {@code tool_use} blocks. Anthropic has no {@code tool} role.
     */
    private Map<String, Object> buildAnthropicMessage(MultimodalMessage msg) {
        if ("tool".equals(msg.getRole())) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("type", "tool_result");
            result.put("tool_use_id", msg.getToolCallId() == null ? "" : msg.getToolCallId());
            // Text alone stays a string; with an image the result is text and image blocks, which Anthropic takes.
            result.put("content", buildContent(msg));
            if (Boolean.TRUE.equals(msg.getToolError())) {
                result.put("is_error", true);
            }
            return Map.of("role", "user", "content", List.of(result));
        }
        if ("assistant".equals(msg.getRole()) && carriesThinking(msg)) {
            // Thinking first, as Anthropic wrote it and in its order, then the text and the tool calls. The
            // blocks are signed, so they go back exactly as they came.
            List<Object> blocks = new ArrayList<>();
            for (ContentBlock b : msg.getContent()) {
                if (b instanceof ContentBlock.ThinkingBlock || b instanceof ContentBlock.RedactedThinkingBlock) {
                    blocks.add(thinkingBlock(b));
                }
            }
            String text = extractText(msg);
            if (!text.isEmpty()) blocks.add(Map.of("type", "text", "text", text));
            if (msg.getToolCalls() != null) {
                for (com.dvarahq.core.model.ToolCall tc : msg.getToolCalls()) {
                    blocks.add(Map.of(
                            "type", "tool_use",
                            "id", tc.getId() == null ? "" : tc.getId(),
                            "name", tc.getName() == null ? "" : tc.getName(),
                            "input", parseToolArguments(tc.getArguments())));
                }
            }
            return Map.of("role", msg.getRole(), "content", blocks);
        }
        if (msg.getToolCalls() != null && !msg.getToolCalls().isEmpty()) {
            List<Object> blocks = new ArrayList<>();
            String text = extractText(msg);
            if (!text.isEmpty()) blocks.add(Map.of("type", "text", "text", text));
            for (com.dvarahq.core.model.ToolCall tc : msg.getToolCalls()) {
                blocks.add(Map.of(
                        "type", "tool_use",
                        "id", tc.getId() == null ? "" : tc.getId(),
                        "name", tc.getName() == null ? "" : tc.getName(),
                        "input", parseToolArguments(tc.getArguments())));
            }
            return Map.of("role", msg.getRole(), "content", blocks);
        }
        return Map.of("role", msg.getRole(), "content", buildContent(msg));
    }

    private static boolean carriesThinking(MultimodalMessage msg) {
        return msg.getContent() != null && msg.getContent().stream().anyMatch(
                b -> b instanceof ContentBlock.ThinkingBlock || b instanceof ContentBlock.RedactedThinkingBlock);
    }

    /**
     * The thinking budget, in tokens, for OpenAI's reasoning effort: Anthropic's minimum for {@code low}, and a
     * few times more for each level up, short of the size Anthropic advises sending as a batch instead.
     */
    static final Map<String, Integer> THINKING_BUDGETS = Map.of(
            "low", 1024, "medium", 4096, "high", 16384, "xhigh", 32000);

    /** Claude models with extended thinking: Claude 3.7 Sonnet and every model from Claude 4 on. */
    private static final java.util.regex.Pattern THINKING_MODEL = java.util.regex.Pattern.compile(
            "(^|[/.:])claude-(3-7-|(opus|sonnet|haiku)-[4-9]|[4-9])");

    /** Whether the model has extended thinking. */
    static boolean thinks(String model) {
        return model != null && THINKING_MODEL.matcher(model).find();
    }

    /**
     * A reasoning effort from a request in another API (Chat Completions, Cursor) as Anthropic's extended
     * thinking: {@code thinking: {type: enabled, budget_tokens}}. {@code max_tokens} becomes the budget plus the
     * answer's own limit, so thinking does not eat the answer. Thinking takes no temperature but 1 and no top_p
     * below 0.95, so a request with one is refused rather than served without what it asked for. An effort of
     * {@code none} or {@code minimal} asks for no thinking. A model without extended thinking is sent no
     * thinking, and that is logged. A Messages API request's own {@code thinking} goes on as it came instead.
     */
    private void thinkFor(ChatRequest request, Map<String, Object> body) {
        String effort = request.getReasoningEffort();
        if (effort == null || (request.getAnthropic() != null && request.getAnthropic().thinking() != null)) {
            return;
        }
        if ("none".equals(effort) || "minimal".equals(effort)) {
            log.debug("Reasoning effort {} asks for no thinking; none is sent to Anthropic", effort);
            return;
        }
        Integer budget = THINKING_BUDGETS.get(effort);
        if (budget == null) {
            throw new GatewayException("INVALID_REQUEST", "reasoning_effort " + effort
                    + " is not one Anthropic's extended thinking can take; use low, medium, high or xhigh.");
        }
        if (!thinks(request.getModel())) {
            log.debug("Model {} has no extended thinking; reasoning effort {} is not sent to it", request.getModel(), effort);
            return;
        }
        if (request.getTemperature() != null && request.getTemperature() != 1.0) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY", "reasoning_effort turns on Anthropic's extended "
                    + "thinking, which takes no temperature but 1; send one or the other.");
        }
        if (request.getTopP() != null && request.getTopP() < 0.95) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY", "reasoning_effort turns on Anthropic's extended "
                    + "thinking, which takes no top_p below 0.95; send one or the other.");
        }
        int answer = request.getMaxTokens() != null ? request.getMaxTokens() : DEFAULT_MAX_TOKENS;
        body.put("max_tokens", budget + answer);
        body.put("thinking", Map.of("type", "enabled", "budget_tokens", budget));
    }

    @Override
    public boolean takesReasoningEffort() {
        return true;
    }

    /** A thinking or redacted-thinking block in Anthropic's shape. */
    private static Map<String, Object> thinkingBlock(ContentBlock block) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (block instanceof ContentBlock.RedactedThinkingBlock r) {
            out.put("type", "redacted_thinking");
            out.put("data", r.data());
            return out;
        }
        ContentBlock.ThinkingBlock t = (ContentBlock.ThinkingBlock) block;
        out.put("type", "thinking");
        out.put("thinking", t.thinking() == null ? "" : t.thinking());
        if (t.signature() != null) {
            out.put("signature", t.signature());
        }
        return out;
    }

    /** Anthropic {@code tool_use.input} is a JSON object; the internal args are a
     *  JSON string — parse them, defaulting to an empty object on any failure. */
    private Object parseToolArguments(String arguments) {
        if (arguments == null || arguments.isBlank()) return Map.of();
        try {
            return JsonMapper.instance().readValue(arguments, Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }

    /** Maps an OpenAI-style {@code tool_choice} to the Anthropic shape. */
    private Object mapToolChoice(Object choice) {
        if (choice instanceof String s) {
            return switch (s) {
                case "required" -> Map.of("type", "any");
                default -> Map.of("type", "auto"); // "auto"/"none" → auto (Anthropic has no 'none')
            };
        }
        if (choice instanceof Map<?, ?> m && m.get("function") instanceof Map<?, ?> f
                && f.get("name") != null) {
            return Map.of("type", "tool", "name", f.get("name").toString());
        }
        return Map.of("type", "auto");
    }

    /** Serializes an Anthropic {@code tool_use.input} object back to the raw
     *  JSON-string form the internal {@link com.dvarahq.core.model.ToolCall} carries. */
    private String serializeToolInput(Object input) {
        if (input == null) return "{}";
        try {
            return JsonMapper.instance().writeValueAsString(input);
        } catch (Exception e) {
            return input.toString();
        }
    }

    private String extractText(MultimodalMessage msg) {
        if (msg.getContent() == null) return "";
        return msg.getContent().stream()
                .filter(b -> b instanceof ContentBlock.TextBlock)
                .map(b -> ((ContentBlock.TextBlock) b).text())
                .collect(Collectors.joining("\n"));
    }

    /**
     * Anthropic accepts {@code content} as either a string (text-only) or a list of typed
     * blocks. Text-only messages use the string form; any non-text block switches to typed blocks.
     */
    private Object buildContent(MultimodalMessage msg) {
        if (msg.getContent() == null || msg.getContent().isEmpty()) return "";
        boolean allText = msg.getContent().stream().allMatch(b -> b instanceof ContentBlock.TextBlock);
        if (allText) return extractText(msg);
        return msg.getContent().stream()
                .map(b -> switch (b) {
                    case ContentBlock.TextBlock tb -> Map.<String, Object>of(
                            "type", "text",
                            "text", tb.text());
                    // A URL is Anthropic's url source; wrapped as base64 it was refused.
                    case ContentBlock.ImageBlock ib -> Map.<String, Object>of(
                            "type", "image",
                            "source", ib.isUrl()
                                    ? Map.of("type", "url", "url", ib.data())
                                    : Map.of(
                                            "type", "base64",
                                            "media_type", ib.mediaType(),
                                            "data", ib.data()));
                    case ContentBlock.ThinkingBlock tb -> thinkingBlock(tb);
                    case ContentBlock.RedactedThinkingBlock rb -> thinkingBlock(rb);
                    // No default: the switch is exhaustive over ContentBlock's permitted kinds, so a
                    // new kind is a compile error here rather than a block silently relayed as text.
                })
                .collect(Collectors.toList());
    }

    private ChatResponse mapToInternal(AnthropicResponse ar, String model, ResponseFormat format) {
        String text;
        String finishReason;
        List<com.dvarahq.core.model.ToolCall> toolCalls = null;
        List<ContentBlock> content = new ArrayList<>();

        if (format instanceof ResponseFormat.JsonSchema) {
            // Extract tool_use input as JSON text
            text = ar.getContent().stream()
                    .filter(c -> "tool_use".equals(c.getType()))
                    .map(c -> {
                        try {
                            return JsonMapper.instance().writeValueAsString(c.getInput());
                        } catch (Exception e) {
                            return c.getInput() != null ? c.getInput().toString() : "";
                        }
                    })
                    .findFirst()
                    .orElse("");
            // Map tool_use stop reason to stop
            finishReason = "stop";
        } else {
            // Thinking comes back as it came, signature and all, ahead of the answer.
            for (AnthropicResponse.ContentItem c : ar.getContent()) {
                if ("thinking".equals(c.getType())) {
                    content.add(new ContentBlock.ThinkingBlock(c.getThinking(), c.getSignature()));
                } else if ("redacted_thinking".equals(c.getType())) {
                    content.add(new ContentBlock.RedactedThinkingBlock(c.getData()));
                }
            }
            text = ar.getContent().stream()
                    .filter(c -> "text".equals(c.getType()))
                    .map(AnthropicResponse.ContentItem::getText)
                    .filter(java.util.Objects::nonNull)
                    .collect(Collectors.joining("\n"));
            // Relay the model's tool_use blocks back as tool calls.
            List<com.dvarahq.core.model.ToolCall> calls = ar.getContent().stream()
                    .filter(c -> "tool_use".equals(c.getType()))
                    .map(c -> com.dvarahq.core.model.ToolCall.builder()
                            .id(c.getId())
                            .name(c.getName())
                            .arguments(serializeToolInput(c.getInput()))
                            .build())
                    .toList();
            if (!calls.isEmpty()) toolCalls = calls;
            finishReason = "tool_use".equals(ar.getStopReason()) ? "tool_calls"
                    : ("end_turn".equals(ar.getStopReason()) ? "stop" : ar.getStopReason());
        }

        content.add(new ContentBlock.TextBlock(text));

        Map<String, String> gatewayHeaders = null;
        if (format instanceof ResponseFormat.JsonSchema js && js.strict()) {
            gatewayHeaders = Map.of("X-Gateway-Strict-Downgraded", "true");
        }

        return ChatResponse.builder()
                .id(ar.getId())
                .object("chat.completion")
                .created(Instant.now().getEpochSecond())
                .model(model)
                .choices(List.of(
                        ChatResponse.Choice.builder()
                                .index(0)
                                .message(MultimodalMessage.builder()
                                        .role("assistant")
                                        .content(content)
                                        .toolCalls(toolCalls)
                                        .build())
                                .finishReason(finishReason)
                                .build()
                ))
                // Null where the upstream reported nothing: a zeroed block would claim the call
                // consumed nothing, which the metering path cannot tell from a real zero.
                .usage(ar.getUsage() == null ? null : withThinking(
                        usage(ar.getUsage().getInputTokens(), ar.getUsage().getCacheReadInputTokens(),
                                ar.getUsage().getCacheCreationInputTokens(), ar.getUsage().getOutputTokens()),
                        ar.getUsage().getOutputTokensDetails()))
                .gatewayHeaders(gatewayHeaders)
                .build();
    }

    @Override
    public ProviderCapabilities capabilities() {
        return new ProviderCapabilities(true, true, true, true, true, servesBatches(), true, 200_000);
    }

    // -------------------------------------------------------------------------
    // Batches
    // -------------------------------------------------------------------------

    /**
     * Whether this provider serves the OpenAI Batch API: Anthropic's own API with a store for the input files. A
     * provider that speaks the Messages API elsewhere does not, unless it says so by overriding this.
     */
    protected boolean servesBatches() {
        return getClass() == AnthropicProvider.class && batchInputFiles != null;
    }

    private AnthropicBatches batches() {
        if (!servesBatches()) {
            throw new UnsupportedOperationException("Batch API not supported by provider: " + name());
        }
        return new AnthropicBatches(this, restClient, batchInputFiles);
    }

    @Override
    public String uploadFile(byte[] content, String filename, String purpose) {
        return batches().uploadFile(content, filename, purpose);
    }

    @Override
    public String createBatch(String requestJson) {
        return batches().createBatch(requestJson);
    }

    @Override
    public String getBatch(String batchId) {
        return batches().getBatch(batchId);
    }

    @Override
    public String cancelBatch(String batchId) {
        return batches().cancelBatch(batchId);
    }

    @Override
    public byte[] getFileContent(String fileId) {
        return batches().getFileContent(fileId);
    }

    /** A request as the {@code params} of a Message Batch request: the body a message call would send. */
    Map<String, Object> batchParams(ChatRequest request) {
        return buildBody(request);
    }

    /** The headers a batch call sends: the API version and the credential. */
    void batchHeaders(HttpHeaders headers) {
        versionHeader(headers, apiVersion);
        authorize(headers);
    }

    /**
     * A batch result's message as the gateway's response, under the model Anthropic names. A batch result does not
     * say what response format its request asked for; a message whose only tool call is the structured-output tool
     * was asked for a JSON schema, so its input is the answer.
     */
    ChatResponse batchCompletion(JsonNode message) {
        AnthropicResponse ar = JsonMapper.instance().convertValue(message, AnthropicResponse.class);
        boolean structured = ar.getContent() != null && !ar.getContent().isEmpty() && ar.getContent().stream()
                .filter(c -> "tool_use".equals(c.getType()))
                .allMatch(c -> STRUCTURED_OUTPUT_TOOL.equals(c.getName()))
                && ar.getContent().stream().anyMatch(c -> "tool_use".equals(c.getType()));
        ResponseFormat format = structured
                ? new ResponseFormat.JsonSchema(STRUCTURED_OUTPUT_TOOL, Map.of(), false) : null;
        return mapToInternal(ar, ar.getModel(), format);
    }

    @Override
    protected List<String> modelPrefixes() {
        return List.of("claude");
    }

    @Override
    public java.util.List<com.dvarahq.core.provider.ModelInfo> listModels() {
        AnthropicModelList response = restClient.get()
                .uri("/v1/models")
                .retrieve()
                .body(AnthropicModelList.class);
        if (response == null || response.data == null) return List.of();
        return response.data.stream()
                .map(m -> new com.dvarahq.core.provider.ModelInfo(
                        m.id, "anthropic",
                        m.createdAt != null ? Instant.parse(m.createdAt).getEpochSecond() : 0L))
                .toList();
    }

    // -------------------------------------------------------------------------
    // Usage
    // -------------------------------------------------------------------------

    /**
     * Anthropic's {@code input_tokens} leaves out the tokens read from and written to the prompt
     * cache. They are input all the same, so the gateway's input count adds them back, and they are
     * reported as the breakdown of that count.
     */
    /** The usage with the thinking tokens, when Anthropic reported them, as the reasoning part of the output. */
    private static ChatResponse.Usage withThinking(ChatResponse.Usage usage, Map<String, Object> outputDetails) {
        if (outputDetails != null && outputDetails.get("thinking_tokens") instanceof Number thinking) {
            usage.setReasoningTokens(thinking.intValue());
        }
        return usage;
    }

    static ChatResponse.Usage usage(int input, int cacheRead, int cacheWrite, int output) {
        int prompt = input + cacheRead + cacheWrite;
        return ChatResponse.Usage.builder()
                .promptTokens(prompt)
                .completionTokens(output)
                .totalTokens(prompt + output)
                .cachedInputTokens(cacheRead)
                .cacheWriteTokens(cacheWrite)
                .build();
    }

    /**
     * Anthropic's usage block as the gateway's usage: the cache parts as {@link #usage(int, int, int, int)}
     * counts them, and the thinking tokens, when Anthropic reports them, as the reasoning part of the output.
     * Null when there is no usage block.
     */
    static ChatResponse.Usage usage(JsonNode u) {
        if (u == null || !u.isObject()) {
            return null;
        }
        ChatResponse.Usage out = usage(u.path("input_tokens").asInt(), u.path("cache_read_input_tokens").asInt(),
                u.path("cache_creation_input_tokens").asInt(), u.path("output_tokens").asInt());
        out.setReasoningTokens(u.path("output_tokens_details").path("thinking_tokens").asInt(0));
        return out;
    }

    /**
     * A stream's usage: the input side from message_start, the output count from message_delta,
     * whose {@code output_tokens} is the running total. Null when neither event carried usage, so
     * the call is metered on an estimate and says so.
     */
    static ChatResponse.Usage streamedUsage(JsonNode start, JsonNode delta) {
        boolean hasStart = start != null && start.isObject();
        boolean hasDelta = delta != null && delta.isObject();
        if (!hasStart && !hasDelta) {
            return null;
        }
        JsonNode in = hasStart ? start : delta;
        int output = hasDelta && delta.has("output_tokens")
                ? delta.path("output_tokens").asInt() : (hasStart ? start.path("output_tokens").asInt() : 0);
        ChatResponse.Usage out = usage(in.path("input_tokens").asInt(), in.path("cache_read_input_tokens").asInt(),
                in.path("cache_creation_input_tokens").asInt(), output);
        JsonNode details = hasDelta && delta.has("output_tokens_details") ? delta : (hasStart ? start : delta);
        out.setReasoningTokens(details.path("output_tokens_details").path("thinking_tokens").asInt(0));
        return out;
    }

    // -------------------------------------------------------------------------
    // SSE stream iterator
    // -------------------------------------------------------------------------

    // Package-private so tests can drive the parser from a literal stream.
    static class AnthropicSseIterator implements Iterator<SseChunk>, AutoCloseable, ReleasableUpstream {

        private final BufferedReader reader;
        private final AutoCloseable transport;   // the body stream; closing it bypasses the reader's lock
        private final String model;
        private final boolean jsonSchemaMode;
        private SseChunk next;
        private boolean done;
        private String messageId;
        /** A stop reason arrived (message_delta); the stream may end after it, never before. */
        private boolean finished;
        /** The usage message_start reported: the input side, final from the first event. */
        private JsonNode startUsage;
        /**
         * Content-block index → tool-call index. Anthropic numbers every block, text ones
         * included, so the first tool_use block of a reply may be block 1; a consumer sees tool calls
         * numbered from zero in order of appearance, whatever their block numbers.
         */
        private final Map<Integer, Integer> toolIndexes = new LinkedHashMap<>();
        /** Content-block index → thinking-block index, numbered the same way. */
        private final Map<Integer, Integer> thinkingIndexes = new LinkedHashMap<>();
        /**
         * Whether every event is handed on as a chunk carrying the event itself ({@link AnthropicEvent}), for a
         * caller that is sent Anthropic's stream as it came. Events that carry no content are then chunks with
         * no content, and the stream ends on message_stop rather than on message_delta.
         */
        private final boolean passthrough;
        /**
         * Content-block index → its type, so an event of a block the gateway does not read is marked opaque, and
         * the input of a server tool's call is not read as a tool call's arguments.
         */
        private final Map<Integer, String> blockTypes = new LinkedHashMap<>();
        private String stopFinishReason;
        private ChatResponse.Usage stopUsage;
        /** The event being read, set while a chunk is made from it. */
        private AnthropicEvent event;

        AnthropicSseIterator(BufferedReader reader, String model, boolean jsonSchemaMode) {
            this(() -> { }, reader, model, jsonSchemaMode);
        }

        AnthropicSseIterator(AutoCloseable transport, BufferedReader reader, String model, boolean jsonSchemaMode) {
            this(transport, reader, model, jsonSchemaMode, false);
        }

        AnthropicSseIterator(AutoCloseable transport, BufferedReader reader, String model, boolean jsonSchemaMode,
                             boolean passthrough) {
            this.transport = transport;
            this.reader = reader;
            this.model = model;
            this.jsonSchemaMode = jsonSchemaMode;
            this.passthrough = passthrough;
        }

        /** The chunk, carrying the event it was read from when events are handed on. */
        private SseChunk emit(SseChunk chunk) {
            return passthrough ? chunk.toBuilder().anthropicEvent(event).build() : chunk;
        }

        /** An event that carries no content: a chunk of its own when events are handed on, else nothing. */
        private SseChunk skip() {
            return passthrough ? SseChunk.builder().id(messageId).model(model).anthropicEvent(event).done(false).build() : null;
        }

        private static final java.util.Set<String> READ_BLOCKS =
                java.util.Set.of("text", "thinking", "redacted_thinking", "tool_use");

        @Override
        public boolean hasNext() {
            if (next != null) return true;   // the last chunk may be read with the stream already done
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
                String currentEvent = null;
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("event: ")) {
                        currentEvent = line.substring(7).trim();
                        continue;
                    }
                    if (!line.startsWith("data: ")) continue;
                    if (currentEvent == null) continue;

                    String data = line.substring(6).trim();
                    JsonNode node = JsonMapper.instance().readTree(data);
                    if ("content_block_start".equals(currentEvent) && node.hasNonNull("index")) {
                        blockTypes.put(node.get("index").asInt(), node.path("content_block").path("type").asText(""));
                    }
                    if (passthrough) {
                        String blockType = node.hasNonNull("index") && currentEvent.startsWith("content_block_")
                                ? blockTypes.get(node.get("index").asInt()) : null;
                        event = new AnthropicEvent(currentEvent, data, blockType != null && !READ_BLOCKS.contains(blockType));
                    }

                    switch (currentEvent) {
                        case "message_start":
                            if (node.has("message") && node.get("message").has("id")) {
                                messageId = node.get("message").get("id").asText();
                            }
                            // The input side is final here; the output count arrives on message_delta.
                            startUsage = node.path("message").path("usage");
                            currentEvent = null;
                            if (passthrough) return skip();
                            continue;

                        case "content_block_start":
                            // A tool_use block opens a streamed tool call: its id and name arrive here,
                            // its arguments follow as input_json_delta fragments on the same block index.
                            // In JSON-schema mode the block is the structured output itself and stays text.
                            JsonNode block = node.path("content_block");
                            currentEvent = null;
                            String blockType = block.path("type").asText(null);
                            if ("thinking".equals(blockType) || "redacted_thinking".equals(blockType)) {
                                int thought = openedThinkingIndex(node);
                                ThinkingDelta opened = "redacted_thinking".equals(blockType)
                                        ? ThinkingDelta.redacted(thought, block.path("data").asText(""))
                                        : new ThinkingDelta(thought, block.path("thinking").asText(""),
                                                block.hasNonNull("signature") && !block.path("signature").asText().isEmpty()
                                                        ? block.path("signature").asText() : null, null);
                                return emit(SseChunk.builder().id(messageId).model(model).thinking(opened).done(false).build());
                            }
                            if (jsonSchemaMode || !"tool_use".equals(blockType)) {
                                if (passthrough) return skip();
                                continue;
                            }
                            int opened = openedToolIndex(node);
                            return emit(SseChunk.builder()
                                    .id(messageId)
                                    .model(model)
                                    .toolCalls(List.of(ToolCallDelta.open(opened,
                                            block.path("id").asText(null), block.path("name").asText(null), null)))
                                    .done(false)
                                    .build());

                        case "content_block_delta":
                            JsonNode delta = node.path("delta");
                            String deltaType = delta.path("type").asText(null);
                            currentEvent = null;

                            if ("thinking_delta".equals(deltaType) || "signature_delta".equals(deltaType)) {
                                int thought = continuedThinkingIndex(node);
                                ThinkingDelta fragment = "thinking_delta".equals(deltaType)
                                        ? ThinkingDelta.text(thought, delta.path("thinking").asText(""))
                                        : ThinkingDelta.signature(thought, delta.path("signature").asText(""));
                                return emit(SseChunk.builder().id(messageId).model(model).thinking(fragment).done(false).build());
                            }
                            if ("input_json_delta".equals(deltaType) && serverToolInput(node)) {
                                // The input of a call that runs at Anthropic (server_tool_use): not a tool call
                                // the caller runs, and not text.
                                if (passthrough) return skip();
                                continue;
                            }
                            if ("input_json_delta".equals(deltaType) && !jsonSchemaMode) {
                                String partial = delta.path("partial_json").asText(null);
                                if (partial == null || partial.isEmpty()) {
                                    if (passthrough) return skip();
                                    continue;
                                }
                                return emit(SseChunk.builder()
                                        .id(messageId)
                                        .model(model)
                                        .toolCalls(List.of(ToolCallDelta.arguments(continuedToolIndex(node), partial)))
                                        .done(false)
                                        .build());
                            }
                            if (passthrough && event.opaque()) {
                                return skip();   // a block the gateway does not read: no text of its own
                            }
                            String text = "input_json_delta".equals(deltaType)
                                    ? delta.path("partial_json").asText(null)
                                    : (passthrough && !"text_delta".equals(deltaType) ? null : delta.path("text").asText(null));
                            return emit(SseChunk.builder()
                                    .id(messageId)
                                    .model(model)
                                    .delta(text)
                                    .done(false)
                                    .build());

                        case "message_delta":
                            String stopReason = node.path("delta").path("stop_reason").asText(null);
                            String finishReason;
                            if (jsonSchemaMode && "tool_use".equals(stopReason)) {
                                finishReason = "stop";
                            } else if ("tool_use".equals(stopReason)) {
                                finishReason = "tool_calls"; // the same word the non-streaming path uses
                            } else {
                                finishReason = "end_turn".equals(stopReason) ? "stop" : stopReason;
                            }
                            currentEvent = null;
                            finished = true;
                            if (passthrough) {
                                // The stream ends on message_stop, which is handed on too.
                                stopFinishReason = finishReason;
                                stopUsage = streamedUsage(startUsage, node.path("usage"));
                                return emit(SseChunk.builder().id(messageId).model(model)
                                        .finishReason(finishReason).usage(stopUsage).done(false).build());
                            }
                            return SseChunk.builder()
                                    .id(messageId)
                                    .model(model)
                                    .delta(null)
                                    .finishReason(finishReason)
                                    .usage(streamedUsage(startUsage, node.path("usage")))
                                    .done(true)
                                    .build();

                        case "message_stop":
                            if (!finished) {
                                throw fail("Anthropic stream stopped before a stop reason; the answer is incomplete");
                            }
                            done = true;
                            closeReader();
                            currentEvent = null;
                            if (passthrough) {
                                return emit(SseChunk.builder().id(messageId).model(model)
                                        .finishReason(stopFinishReason).usage(stopUsage).done(true).build());
                            }
                            return null;

                        case "error":
                            // An overloaded or failing upstream reports it in-band, part-way through.
                            JsonNode error = node.path("error");
                            throw fail("Anthropic stream sent an error part-way: "
                                    + error.path("message").asText(error.path("type").asText(node.toString())));

                        default:
                            currentEvent = null;
                            if (passthrough) return skip();
                            continue;
                    }
                }
                if (!finished) {
                    throw fail("Anthropic stream ended before a stop reason; the answer is incomplete");
                }
                done = true;
                closeReader();
                return null;
            } catch (IOException e) {
                done = true;
                closeReader();
                throw new GatewayException("PROVIDER_ERROR",
                        "Error reading Anthropic stream: " + e.getMessage(), e);
            }
        }

        /** Close the body stream, not the reader: a read parked in readLine() holds the reader's lock. */
        @Override
        public void releaseTransport() {
            try { transport.close(); } catch (Exception ignored) { }
        }

        @Override
        public void close() {
            closeReader();
        }

        private void closeReader() {
            try { reader.close(); } catch (IOException ignored) {}
        }

        /**
         * The tool-call index for the block a tool_use opener names, assigned in order of first
         * appearance. Anthropic always sends the block index; a stream without one is not a stream this
         * decoder can attribute, and guessing would invent or merge calls.
         */
        private int openedToolIndex(JsonNode event) {
            if (!event.hasNonNull("index")) {
                throw fail("Anthropic stream opened a tool_use block without an index");
            }
            return toolIndexes.computeIfAbsent(event.get("index").asInt(), k -> toolIndexes.size());
        }

        /** The thinking-block index for a thinking or redacted-thinking opener, in order of appearance. */
        private int openedThinkingIndex(JsonNode event) {
            if (!event.hasNonNull("index")) {
                throw fail("Anthropic stream opened a thinking block without an index");
            }
            return thinkingIndexes.computeIfAbsent(event.get("index").asInt(), k -> thinkingIndexes.size());
        }

        /** The thinking-block index a fragment continues; it must continue a block that was opened. */
        private int continuedThinkingIndex(JsonNode event) {
            Integer index = event.hasNonNull("index") ? thinkingIndexes.get(event.get("index").asInt()) : null;
            if (index == null) {
                throw fail("Anthropic stream sent thinking for a block that was never opened");
            }
            return index;
        }

        /** The tool-call index a fragment continues; it must continue a block that was opened. */
        /** Whether the event continues a block that was opened as something other than a tool_use block. */
        private boolean serverToolInput(JsonNode event) {
            String type = event.hasNonNull("index") ? blockTypes.get(event.get("index").asInt()) : null;
            return type != null && !"tool_use".equals(type);
        }

        private int continuedToolIndex(JsonNode event) {
            Integer index = event.hasNonNull("index") ? toolIndexes.get(event.get("index").asInt()) : null;
            if (index == null) {
                throw fail("Anthropic stream sent tool-call arguments for a block that was never opened");
            }
            return index;
        }

        /** Ends the stream cleanly before a provider error propagates: no further reads, reader closed. */
        private GatewayException fail(String message) {
            done = true;
            closeReader();
            return new GatewayException("PROVIDER_ERROR", message);
        }
    }

    // -------------------------------------------------------------------------
    // Inner response DTOs (Anthropic wire format)
    // -------------------------------------------------------------------------

    @Data @JsonIgnoreProperties(ignoreUnknown = true)
    private static class AnthropicResponse {
        private String id;
        private String type;
        private String role;
        private List<ContentItem> content;
        private String model;
        @JsonProperty("stop_reason")   private String stopReason;
        @JsonProperty("stop_sequence") private String stopSequence;
        private Usage usage;

        @Data @JsonIgnoreProperties(ignoreUnknown = true)
        static class ContentItem {
            private String type;
            private String text;
            private String id;
            private String name;
            private Object input;
            private String thinking;
            private String signature;
            /** A redacted_thinking block's encrypted content. */
            private String data;
        }

        @Data @JsonIgnoreProperties(ignoreUnknown = true)
        static class Usage {
            @JsonProperty("input_tokens")  private int inputTokens;
            @JsonProperty("output_tokens") private int outputTokens;
            @JsonProperty("cache_read_input_tokens")     private int cacheReadInputTokens;
            @JsonProperty("cache_creation_input_tokens") private int cacheCreationInputTokens;
            /**
             * The thinking part of {@code output_tokens}, when Anthropic reports it. A plain map: the application
             * reads this response with its own JSON library, which takes no tree type from another.
             */
            @JsonProperty("output_tokens_details") private Map<String, Object> outputTokensDetails;
        }
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    private static class AnthropicModelList {
        private List<AnthropicModelEntry> data;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    private static class AnthropicModelEntry {
        private String id;
        @JsonProperty("created_at") private String createdAt;
    }
}