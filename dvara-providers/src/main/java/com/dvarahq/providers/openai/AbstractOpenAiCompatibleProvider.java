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
package com.dvarahq.providers.openai;

import com.dvarahq.providers.support.ProviderErrors;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.ImageRequest;
import com.dvarahq.core.model.ImageResponse;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.OpenAiResponsesBody;
import com.dvarahq.core.model.ResponseFormat;
import com.dvarahq.core.model.SpeechRequest;
import com.dvarahq.core.model.SpeechResponse;
import com.dvarahq.providers.support.OpenAiCompatibleStreamDecoder;
import com.dvarahq.providers.support.StreamTransport;
import com.dvarahq.core.model.SseChunk;
import com.dvarahq.core.provider.AbstractLlmProvider;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.web.client.RestClient;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Shared base for any provider whose chat and streaming surface speaks the OpenAI wire format:
 * the OpenAI, Azure OpenAI, Qwen, DeepSeek, Moonshot, ChatGLM and Grok providers. A new
 * OpenAI-compatible provider extends it rather than copying the body builder, response mapper or
 * stream decoder ({@link OpenAiCompatibleStreamDecoder}, which yields {@link SseChunk}s).
 *
 * <p>Subclasses override {@link #upstreamLabel()} for error messages, {@link #chatUri()} and
 * {@link #chatUriVars(ChatRequest)} when the chat endpoint embeds path variables (Azure OpenAI),
 * and {@link #includeModelInBody()} when the model must not be sent in the body (Azure OpenAI,
 * where it is the deployment name in the URL). Auth, base URL and interceptors are configured on
 * the {@link RestClient} passed to the constructor. Embeddings and {@code listModels} stay
 * provider-specific.
 *
 * <p>It lives in the {@code openai} package because OpenAI is the canonical implementation, and
 * is {@code public} so sibling packages can extend it.
 */
public abstract class AbstractOpenAiCompatibleProvider extends AbstractLlmProvider {

    protected final RestClient restClient;

    protected AbstractOpenAiCompatibleProvider(String name, RestClient restClient) {
        super(name);
        this.restClient = restClient;
    }

    // -------------------------------------------------------------------------
    // Subclass override points
    // -------------------------------------------------------------------------

    /**
     * Human-readable upstream name baked into error messages — e.g.
     * {@code "OpenAI"}, {@code "Azure OpenAI"}, {@code "Qwen"}. Surfaces in
     * {@code GatewayException} bodies that the data plane returns to clients.
     */
    protected abstract String upstreamLabel();

    /**
     * URI template for the chat completions endpoint relative to the
     * configured {@link RestClient} base URL. Default {@code "/chat/completions"}
     * is the canonical OpenAI shape; subclasses with a different shape (e.g.
     * Azure OpenAI's {@code /deployments/{deployment}/chat/completions?api-version=...})
     * override this and also {@link #chatUriVars(ChatRequest)}.
     */
    protected String chatUri() {
        return "/chat/completions";
    }

    /**
     * Variables to substitute into the {@link #chatUri()} template, in
     * declaration order. Default is the empty array — most subclasses don't
     * have per-request URI variables. Azure overrides to inject the
     * deployment name and API version.
     */
    protected Object[] chatUriVars(ChatRequest request) {
        return new Object[0];
    }

    /**
     * Whether the {@code model} field is included in the request body. True
     * for the canonical OpenAI shape (and everything that mirrors it); false
     * for Azure OpenAI, where the model is the URL deployment name and
     * including it in the body is rejected by the upstream. Default true.
     */
    protected boolean includeModelInBody() {
        return true;
    }

    /**
     * The body field the request's token limit is sent under. Default {@code max_tokens}, which every
     * OpenAI-compatible server knows. OpenAI and Azure OpenAI override it: their reasoning models refuse
     * {@code max_tokens} and take {@code max_completion_tokens} ({@link OpenAiTokenLimit}).
     */
    protected String maxTokensField(ChatRequest request) {
        return "max_tokens";
    }


    // -------------------------------------------------------------------------
    // Chat
    // -------------------------------------------------------------------------

    @Override
    public ChatResponse chat(ChatRequest request) {
        if (request.getOpenAiResponses() != null && responsesUri() != null) {
            return responsesChat(request);
        }
        if (responsesUri() != null && ChatViaResponses.needed(request)) {
            return responsesChat(request.toBuilder().openAiResponses(ChatViaResponses.body(request)).build());
        }
        Map<String, Object> body = buildChatBody(request);

        OaiChatResponse oai = restClient.post()
                .uri(chatUri(), chatUriVars(request))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(upstreamLabel(), res, upstreamLabel() + " API error");
                })
                .body(OaiChatResponse.class);

        return mapChatResponse(oai);
    }

    // -------------------------------------------------------------------------
    // The Responses API, sent on as the caller sent it
    // -------------------------------------------------------------------------

    /**
     * This upstream's Responses API path, or null when it has none. A Responses API request on a route to an
     * upstream that has one is sent there as it came, with only the governed edits ({@link OpenAiResponsesBody});
     * otherwise it goes through Chat Completions like any other request.
     */
    protected String responsesUri() {
        return null;
    }

    @Override
    public boolean takesResponsesApi() {
        return responsesUri() != null;
    }

    /** OpenAI's {@code parallel_tool_calls}, sent where the tuning fields are. */
    @Override
    public boolean canDisableParallelToolCalls() {
        return takesOpenAiTuning();
    }

    protected Object[] responsesUriVars(ChatRequest request) {
        return new Object[0];
    }

    /** The model as this upstream names it in a Responses API body. */
    protected String responsesModel(ChatRequest request) {
        return request.getModel();
    }

    private ChatResponse responsesChat(ChatRequest request) {
        OpenAiResponsesBody passthrough = request.getOpenAiResponses();
        String answer = restClient.post()
                .uri(responsesUri(), responsesUriVars(request))
                .contentType(MediaType.APPLICATION_JSON)
                .body(passthrough.governedJson(request, responsesModel(request), false))
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(upstreamLabel(), res, upstreamLabel() + " API error");
                })
                .body(String.class);
        com.fasterxml.jackson.databind.node.ObjectNode response = OpenAiResponsesBody.parseResponse(answer);
        MultimodalMessage message = OpenAiResponsesBody.responseMessage(response);
        String finish = "incomplete".equals(response.path("status").asText(""))
                ? "length" : message.getToolCalls() != null ? "tool_calls" : "stop";
        ChatResponse out = ChatResponse.builder()
                .id(response.path("id").asText(null))
                .object("chat.completion")
                .created(response.path("created_at").asLong(java.time.Instant.now().getEpochSecond()))
                .model(request.getModel())
                .choices(List.of(ChatResponse.Choice.builder().index(0).message(message).finishReason(finish).build()))
                .usage(OpenAiResponsesBody.usage(response.get("usage")))
                .build();
        passthrough.upstreamResponse(response);
        return out;
    }

    private Iterator<SseChunk> responsesStream(ChatRequest request) {
        OpenAiResponsesBody passthrough = request.getOpenAiResponses();
        return restClient.post()
                .uri(responsesUri(), responsesUriVars(request))
                .contentType(MediaType.APPLICATION_JSON)
                .body(passthrough.governedJson(request, responsesModel(request), true))
                .exchange((req, res) -> {
                    if (res.getStatusCode().isError()) {
                        throw ProviderErrors.refusal(upstreamLabel(), res, upstreamLabel() + " streaming error");
                    }
                    java.io.InputStream responseBody = res.getBody();
                    BufferedReader reader = new BufferedReader(new InputStreamReader(responseBody, StandardCharsets.UTF_8));
                    return new com.dvarahq.providers.support.OpenAiResponsesStreamDecoder(
                            () -> StreamTransport.release(res, responseBody), reader, request.getModel(), upstreamLabel());
                }, false);
    }

    // -------------------------------------------------------------------------
    // Videos, for the providers that serve OpenAI's Videos API
    // -------------------------------------------------------------------------

    /** The path of the videos collection, relative to the base URL; a job's paths add its id. */
    protected String videosUri() {
        return "/videos";
    }

    /** Query appended to every videos path, such as an API version; empty for none. */
    protected String videosQuery() {
        return "";
    }

    /** The model as the body of a videos call names it. */
    protected String videosModel(String model) {
        return model;
    }

    /** Whether {@code model}, without any routing prefix, is one of OpenAI's video models. */
    protected static boolean isOpenAiVideoModel(String model) {
        return OpenAiVideos.isVideoModel(model);
    }

    protected com.dvarahq.core.model.VideoJob openAiCreateVideo(com.dvarahq.core.model.VideoRequest request) {
        return OpenAiVideos.create(restClient, upstreamLabel(), videosUri() + videosQuery(), new Object[0], request,
                videosModel(request.getModel()));
    }

    protected com.dvarahq.core.model.VideoJob openAiGetVideo(String jobId) {
        return OpenAiVideos.get(restClient, upstreamLabel(), videosUri() + "/{id}" + videosQuery(),
                new Object[] { jobId });
    }

    protected void openAiDownloadVideo(String jobId, String variant, com.dvarahq.core.model.VideoContentSink sink) {
        String query = videosQuery();
        String uri = videosUri() + "/{id}/content" + (query.isEmpty() ? "?variant={variant}" : query + "&variant={variant}");
        OpenAiVideos.download(restClient, upstreamLabel(), uri, new Object[] { jobId, variant == null ? "video" : variant },
                sink);
    }

    protected com.dvarahq.core.model.VideoJob openAiDeleteVideo(String jobId) {
        return OpenAiVideos.delete(restClient, upstreamLabel(), videosUri() + "/{id}" + videosQuery(),
                new Object[] { jobId });
    }

    // -------------------------------------------------------------------------
    // Batch API passthrough
    //
    // Bodies are relayed verbatim (raw JSON / bytes): the gateway governs +
    // meters at the surface, it does not model the provider's batch schema.
    // URI override points default to the canonical OpenAI shapes; Azure OpenAI
    // overrides them to append its {@code ?api-version=...} query.
    // -------------------------------------------------------------------------

    /** URI template for the Files endpoint (upload). */
    protected String filesUri() {
        return "/files";
    }

    /** URI template for the Batches collection endpoint (create). */
    protected String batchesUri() {
        return "/batches";
    }

    /** URI template for a single Batch resource; the batch id is the sole path var. */
    protected String batchUri() {
        return "/batches/{batchId}";
    }

    /** URI template for a file's raw content; the file id is the sole path var. */
    protected String fileContentUri() {
        return "/files/{fileId}/content";
    }

    /** URI template for cancelling a batch; the batch id is the sole path var. */
    protected String batchCancelUri() {
        return "/batches/{batchId}/cancel";
    }

    // -------------------------------------------------------------------------
    // Images, for the providers that serve OpenAI's Images API
    // -------------------------------------------------------------------------

    /** The path of an Images API operation ({@code generations}, {@code edits}, {@code variations}), relative to the base URL. */
    protected String imagesUri(String operation) {
        return "/images/" + operation;
    }

    protected Object[] imagesUriVars(String model) {
        return new Object[0];
    }

    /** Whether {@code model}, without any routing prefix, is one of OpenAI's image models. */
    protected static boolean isOpenAiImageModel(String model) {
        return OpenAiImages.isImageModel(model);
    }

    /** An image generation over OpenAI's Images API; a provider that serves it calls this. */
    protected ImageResponse openAiImageGeneration(ImageRequest request) {
        return OpenAiImages.generate(restClient, upstreamLabel(), imagesUri("generations"),
                imagesUriVars(request.getModel()), request, includeModelInBody() ? request.getModel() : null);
    }

    /** An image edit over OpenAI's Images API, multipart. */
    protected ImageResponse openAiImageEdit(ImageRequest request) {
        return OpenAiImages.multipart(restClient, upstreamLabel(), imagesUri("edits"), imagesUriVars(request.getModel()),
                request, includeModelInBody() ? request.getModel() : null, "image edit");
    }

    /** Variations of one image over OpenAI's Images API, multipart. */
    protected ImageResponse openAiImageVariation(ImageRequest request) {
        return OpenAiImages.multipart(restClient, upstreamLabel(), imagesUri("variations"),
                imagesUriVars(request.getModel()), request, includeModelInBody() ? request.getModel() : null,
                "image variation");
    }

    // -------------------------------------------------------------------------
    // Speech, for the providers that serve OpenAI's speech API
    // -------------------------------------------------------------------------

    /** The path of the speech API, relative to the base URL. */
    protected String speechUri() {
        return "/audio/speech";
    }

    protected Object[] speechUriVars(String model) {
        return new Object[0];
    }

    /** Whether {@code model}, without any routing prefix, is one of OpenAI's speech models. */
    protected static boolean isOpenAiSpeechModel(String model) {
        return OpenAiSpeech.isSpeechModel(model);
    }

    /** Speech over OpenAI's speech API; a provider that serves it calls this. */
    protected SpeechResponse openAiSpeech(SpeechRequest request) {
        return OpenAiSpeech.speak(restClient, upstreamLabel(), speechUri(), speechUriVars(request.getModel()),
                request, includeModelInBody() ? request.getModel() : null);
    }

    @Override
    public String uploadFile(byte[] content, String filename, String purpose) {
        MultipartBodyBuilder parts = new MultipartBodyBuilder();
        parts.part("purpose", purpose);
        parts.part("file", new ByteArrayResource(content) {
            @Override
            public String getFilename() {
                return filename;
            }
        }).contentType(MediaType.APPLICATION_OCTET_STREAM);
        return restClient.post()
                .uri(filesUri())
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(parts.build())
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(upstreamLabel(), res, upstreamLabel() + " file upload error");
                })
                .body(String.class);
    }

    @Override
    public String createBatch(String requestJson) {
        return restClient.post()
                .uri(batchesUri())
                .contentType(MediaType.APPLICATION_JSON)
                .body(requestJson)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(upstreamLabel(), res, upstreamLabel() + " batch submit error");
                })
                .body(String.class);
    }

    @Override
    public String getBatch(String batchId) {
        return restClient.get()
                .uri(batchUri(), batchId)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(upstreamLabel(), res, upstreamLabel() + " batch fetch error");
                })
                .body(String.class);
    }

    @Override
    public String cancelBatch(String batchId) {
        return restClient.post()
                .uri(batchCancelUri(), batchId)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(upstreamLabel(), res, upstreamLabel() + " batch cancel error");
                })
                .body(String.class);
    }

    @Override
    public byte[] getFileContent(String fileId) {
        return restClient.get()
                .uri(fileContentUri(), fileId)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(upstreamLabel(), res, upstreamLabel() + " file download error");
                })
                .body(byte[].class);
    }

    // -------------------------------------------------------------------------
    // Streaming
    // -------------------------------------------------------------------------

    @Override
    public Iterator<SseChunk> streamChat(ChatRequest request) {
        if (request.getOpenAiResponses() != null && responsesUri() != null) {
            return responsesStream(request);
        }
        // Chat Completions refuses function tools with a reasoning effort on OpenAI's newest models.
        if (responsesUri() != null && ChatViaResponses.needed(request)) {
            return responsesStream(request.toBuilder().openAiResponses(ChatViaResponses.body(request)).build());
        }
        Map<String, Object> body = buildChatBody(request);
        body.put("stream", true);
        // Ask for real usage. Without this the upstream sends no usage block on a stream and the
        // request is billed on a TokenEstimator guess. The final chunk then carries `usage` with an
        // empty `choices` array, which the stream decoder folds into the chunk carrying the finish
        // reason.
        if (asksForStreamUsage()) {
            body.put("stream_options", Map.of("include_usage", true));
        }

        return restClient.post()
                .uri(chatUri(), chatUriVars(request))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange((req, res) -> {
                    if (res.getStatusCode().isError()) {
                        throw ProviderErrors.refusal(upstreamLabel(), res, upstreamLabel() + " streaming error");
                    }
                    // The body stream is the transport handle, released through StreamTransport:
                    // ClientHttpResponse.close() drains the body first and would wait for a stalled server, and
                    // what returns a parked read differs per HTTP client; StreamTransport knows both.
                    java.io.InputStream responseBody = res.getBody();
                    BufferedReader reader = new BufferedReader(new InputStreamReader(responseBody, StandardCharsets.UTF_8));
                    return new OpenAiCompatibleStreamDecoder(() -> StreamTransport.release(res, responseBody), reader, request.getModel(), upstreamLabel());
                }, false);
    }

    // -------------------------------------------------------------------------
    // Body builder + content translation
    // -------------------------------------------------------------------------

    /**
     * Whether a stream asks the upstream for its usage ({@code stream_options.include_usage}). True for every
     * provider that speaks OpenAI's API in full. A host that refuses the field turns it off; its streams are then
     * billed on the token estimate, as the comment in {@link #streamChat} explains.
     */
    protected boolean asksForStreamUsage() {
        return true;
    }

    protected Map<String, Object> buildChatBody(ChatRequest request) {
        java.util.Set<String> customTools = request.getTools() == null || !takesCustomTools() ? java.util.Set.of()
                : request.getTools().stream().filter(com.dvarahq.core.model.ToolDefinition::isCustom)
                        .map(com.dvarahq.core.model.ToolDefinition::getName)
                        .collect(Collectors.toSet());
        List<Map<String, Object>> messages = request.getMessages().stream()
                .map(m -> serializeMessage(m, customTools))
                .collect(Collectors.toList());

        Map<String, Object> body = new LinkedHashMap<>();
        if (includeModelInBody()) body.put("model", request.getModel());
        body.put("messages", messages);
        if (request.getMaxTokens()   != null) body.put(maxTokensField(request), request.getMaxTokens());
        if (request.getTemperature() != null) body.put("temperature",  request.getTemperature());
        if (request.getTopP()        != null) body.put("top_p",        request.getTopP());
        if (request.getFrequencyPenalty() != null) body.put("frequency_penalty", request.getFrequencyPenalty());
        if (request.getPresencePenalty()  != null) body.put("presence_penalty",  request.getPresencePenalty());
        if (request.getStop() != null) body.put("stop", request.getStop());
        if (request.getSeed() != null) body.put("seed", request.getSeed());
        if (request.getUser() != null) body.put("user", request.getUser());
        if (takesReasoningEffort() && request.getReasoningEffort() != null) {
            body.put("reasoning_effort", request.getReasoningEffort());
        }
        if (takesOpenAiTuning()) {
            if (request.getVerbosity() != null) body.put("verbosity", request.getVerbosity());
            if (request.getPromptCacheKey() != null) body.put("prompt_cache_key", request.getPromptCacheKey());
        }
        applyResponseFormat(body, request.getResponseFormat());
        applyTools(body, request);
        return body;
    }

    /**
     * Serializes one message to the OpenAI wire shape, carrying tool metadata:
     * {@code tool_calls} on an assistant message, {@code tool_call_id} on a
     * {@code tool}-role result message.
     */
    private Map<String, Object> serializeMessage(MultimodalMessage m, java.util.Set<String> customTools) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("role", m.getRole());
        out.put("content", extractContent(m));
        if (m.getToolCalls() != null && !m.getToolCalls().isEmpty()) {
            out.put("tool_calls", m.getToolCalls().stream()
                    .map(tc -> customTools.contains(tc.getName())
                            // A call to a custom tool goes back as one, its input read out of the arguments.
                            ? Map.of(
                                    "id", tc.getId() == null ? "" : tc.getId(),
                                    "type", "custom",
                                    "custom", Map.of(
                                            "name", tc.getName(),
                                            "input", com.dvarahq.core.model.ToolDefinition.customInput(tc.getArguments())))
                            : Map.of(
                                    "id", tc.getId() == null ? "" : tc.getId(),
                                    "type", "function",
                                    "function", Map.of(
                                            "name", tc.getName() == null ? "" : tc.getName(),
                                            "arguments", tc.getArguments() == null ? "" : tc.getArguments())))
                    .collect(Collectors.toList()));
        }
        if (m.getToolCallId() != null) {
            out.put("tool_call_id", m.getToolCallId());
        }
        if (m.getName() != null) {
            out.put("name", m.getName());
        }
        return out;
    }

    /**
     * Relays function-calling tool definitions + {@code tool_choice} in the
     * native OpenAI shape. The gateway is a faithful pipe — it forwards
     * the definitions and forwards the model's {@code tool_calls} back; it runs
     * no agent loop.
     */
    private void applyTools(Map<String, Object> body, ChatRequest request) {
        if (request.getTools() == null || request.getTools().isEmpty()) return;
        body.put("tools", request.getTools().stream()
                .map(t -> {
                    if (t.isCustom() && takesCustomTools()) {
                        return Map.of("type", "custom", "custom", customTool(t));
                    }
                    com.dvarahq.core.model.ToolDefinition f = t.asFunction();
                    Map<String, Object> function = new LinkedHashMap<>();
                    function.put("name", f.getName());
                    if (f.getDescription() != null) function.put("description", f.getDescription());
                    if (f.getParameters() != null) function.put("parameters", f.getParameters());
                    if (f.getStrict() != null && takesOpenAiTuning()) function.put("strict", f.getStrict());
                    return Map.of("type", "function", "function", function);
                })
                .collect(Collectors.toList()));
        if (request.getToolChoice() != null) {
            body.put("tool_choice", request.getToolChoice());
        }
        if (Boolean.FALSE.equals(request.getParallelToolCalls()) && canDisableParallelToolCalls()) {
            body.put("parallel_tool_calls", false);
        }
    }

    private void applyResponseFormat(Map<String, Object> body, ResponseFormat format) {
        if (format == null || format instanceof ResponseFormat.Text) return;
        if (format instanceof ResponseFormat.JsonObject) {
            body.put("response_format", Map.of("type", "json_object"));
        } else if (format instanceof ResponseFormat.JsonSchema js) {
            Map<String, Object> jsonSchema = new LinkedHashMap<>();
            jsonSchema.put("name", js.name());
            jsonSchema.put("schema", js.schema());
            jsonSchema.put("strict", js.strict());
            body.put("response_format", Map.of("type", "json_schema", "json_schema", jsonSchema));
        }
    }

    private Object extractContent(MultimodalMessage msg) {
        if (msg.getContent() == null || msg.getContent().isEmpty()) return "";
        boolean allText = msg.getContent().stream().allMatch(b -> b instanceof ContentBlock.TextBlock);
        if (allText) {
            return msg.getContent().stream()
                    .map(b -> ((ContentBlock.TextBlock) b).text())
                    .collect(Collectors.joining("\n"));
        }
        return msg.getContent().stream()
                // No default: ContentBlock is sealed and both permitted types are handled, so a third
                // one is a compile error here rather than silently becoming the text of its own
                // toString().
                .map(b -> switch (b) {
                    case ContentBlock.TextBlock tb -> (Object) Map.of("type", "text", "text", tb.text());
                    case ContentBlock.ImageBlock ib -> Map.of("type", "image_url", "image_url", imageUrl(ib));
                    // Only an Anthropic provider takes thinking; the dispatcher never sends it here.
                    case ContentBlock.ThinkingBlock _, ContentBlock.RedactedThinkingBlock _ ->
                            throw new GatewayException("UNSUPPORTED_CAPABILITY",
                                    name() + " cannot take extended thinking; only an Anthropic provider can.");
                })
                .collect(Collectors.toList());
    }

    /**
     * OpenAI's {@code image_url} object: a URL the caller sent is passed as-is (wrapping it as base64
     * made OpenAI refuse it with a 400), base64 goes back into a {@code data:} URL, and
     * {@code detail} travels when the caller set it — {@code low} is a fraction of the tokens.
     */
    private static Map<String, Object> imageUrl(ContentBlock.ImageBlock ib) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("url", ib.isUrl() ? ib.data() : "data:" + ib.mediaType() + ";base64," + ib.data());
        if (ib.detail() != null) {
            m.put("detail", ib.detail());
        }
        return m;
    }

    private ChatResponse mapChatResponse(OaiChatResponse oai) {
        if (oai == null || oai.getChoices() == null || oai.getChoices().isEmpty()) {
            // An empty reply is the upstream's failure. Left alone it became a null-pointer message.
            throw new GatewayException("PROVIDER_ERROR", upstreamLabel() + " returned an empty response");
        }
        List<ChatResponse.Choice> choices = oai.getChoices().stream()
                .map(c -> ChatResponse.Choice.builder()
                        .index(c.getIndex())
                        .message(toAssistantMessage(c.getMessage()))
                        .finishReason(c.getFinishReason())
                        .build())
                .toList();

        // Null where the upstream reported nothing: a zeroed block would claim the call consumed
        // nothing, which the metering path cannot tell from a real zero.
        ChatResponse.Usage usage = oai.getUsage() == null ? null : oai.getUsage().toUsage();

        return ChatResponse.builder()
                .id(oai.getId())
                .object("chat.completion")
                .created(oai.getCreated())
                .model(oai.getModel())
                .systemFingerprint(oai.getSystemFingerprint())
                .choices(choices)
                .usage(usage)
                .build();
    }

    /**
     * Maps an upstream assistant message to the internal model, carrying any
     * {@code tool_calls} the model emitted so they reach the client.
     */
    /** A custom tool in Chat Completions' shape, whose grammar sits one level deeper than the Responses API's. */
    private static Map<String, Object> customTool(com.dvarahq.core.model.ToolDefinition t) {
        Map<String, Object> custom = new LinkedHashMap<>();
        custom.put("name", t.getName());
        if (t.getDescription() != null) custom.put("description", t.getDescription());
        Map<String, Object> format = t.getFormat();
        if (format != null && "grammar".equals(String.valueOf(format.get("type")))) {
            custom.put("format", Map.of("type", "grammar", "grammar",
                    Map.of("syntax", String.valueOf(format.get("syntax")),
                            "definition", String.valueOf(format.get("definition")))));
        } else if (format != null) {
            custom.put("format", Map.of("type", "text"));
        }
        return custom;
    }

    private MultimodalMessage toAssistantMessage(OaiChatResponse.OaiMessage m) {
        MultimodalMessage.MultimodalMessageBuilder builder = MultimodalMessage.builder()
                .role(m.getRole() != null ? m.getRole() : "assistant")
                .content(List.of(new ContentBlock.TextBlock(m.getContent() != null ? m.getContent() : "")));
        if (m.getToolCalls() != null && !m.getToolCalls().isEmpty()) {
            builder.toolCalls(m.getToolCalls().stream()
                    .map(tc -> tc.getCustom() != null
                            // A custom tool's input travels as {"input": ...}, the form every provider can replay.
                            ? com.dvarahq.core.model.ToolCall.builder()
                                    .id(tc.getId())
                                    .name(tc.getCustom().getName())
                                    .arguments(com.dvarahq.core.model.ToolDefinition.customArguments(tc.getCustom().getInput()))
                                    .build()
                            : com.dvarahq.core.model.ToolCall.builder()
                                    .id(tc.getId())
                                    .name(tc.getFunction() != null ? tc.getFunction().getName() : null)
                                    .arguments(tc.getFunction() != null ? tc.getFunction().getArguments() : null)
                                    .build())
                    .toList());
        }
        return builder.build();
    }

    // -------------------------------------------------------------------------
    // Wire-format DTOs — shared across every OpenAI-compatible upstream
    // -------------------------------------------------------------------------

    @Data @JsonIgnoreProperties(ignoreUnknown = true)
    static class OaiChatResponse {
        private String id;
        private String object;
        private long created;
        private String model;
        @JsonProperty("system_fingerprint")
        private String systemFingerprint;
        private List<OaiChoice> choices;
        private com.dvarahq.providers.support.OpenAiUsage usage;

        @Data @JsonIgnoreProperties(ignoreUnknown = true)
        static class OaiChoice {
            private int index;
            private OaiMessage message;
            @JsonProperty("finish_reason") private String finishReason;
        }

        @Data @JsonIgnoreProperties(ignoreUnknown = true)
        static class OaiMessage {
            private String role;
            private String content;
            @JsonProperty("tool_calls") private List<OaiToolCall> toolCalls;
        }

        @Data @JsonIgnoreProperties(ignoreUnknown = true)
        static class OaiToolCall {
            private String id;
            private String type;
            private OaiFunction function;
            private OaiCustom custom;

            @Data @JsonIgnoreProperties(ignoreUnknown = true)
            static class OaiFunction {
                private String name;
                private String arguments;
            }

            @Data @JsonIgnoreProperties(ignoreUnknown = true)
            static class OaiCustom {
                private String name;
                private String input;
            }
        }
    }

    // -------------------------------------------------------------------------
    // Model catalogue helper — shared across OpenAI-compatible providers
    // -------------------------------------------------------------------------

    /**
     * Helper that hits the canonical {@code GET /models} endpoint and returns
     * the catalogue as {@link com.dvarahq.core.provider.ModelInfo} entries.
     * Tolerates missing or non-standard responses by returning an empty list
     * rather than throwing — many OpenAI-compatible upstreams either don't
     * implement {@code /models} or return a divergent shape.
     *
     * <p>Subclasses that need a different URL path (e.g. Azure's
     * {@code /models?api-version=...}) should override
     * {@link com.dvarahq.core.provider.LlmProvider#listModels()} directly
     * rather than calling this.
     *
     * @param defaultOwner fallback {@code ownedBy} when the upstream omits it
     */
    // -------------------------------------------------------------------------
    // Speech to text, for the providers that serve OpenAI's Audio API
    // -------------------------------------------------------------------------

    /** The path of the transcription operation, relative to the base URL. */
    protected String transcriptionsUri() {
        return "/audio/transcriptions";
    }

    protected Object[] transcriptionsUriVars(String model) {
        return new Object[0];
    }

    /** {@code model} as the upstream names it: the caller's model without this provider's routing prefix. */
    protected String transcriptionModel(String model) {
        return model;
    }

    /** Whether {@code model}, without any routing prefix, is one of OpenAI's speech-to-text models. */
    protected static boolean isOpenAiTranscriptionModel(String model) {
        return OpenAiTranscriptions.isTranscriptionModel(model);
    }

    /** A transcription over OpenAI's Audio API; a provider that serves it calls this. */
    protected com.dvarahq.core.model.TranscriptionResponse openAiTranscription(
            com.dvarahq.core.model.TranscriptionRequest request) {
        String upstreamModel = transcriptionModel(request.getModel());
        return OpenAiTranscriptions.transcribe(restClient, upstreamLabel(), transcriptionsUri(),
                transcriptionsUriVars(request.getModel()), request, includeModelInBody() ? upstreamModel : null,
                OpenAiTranscriptions.returnsVerboseJson(upstreamModel));
    }

    protected List<com.dvarahq.core.provider.ModelInfo> listOaiCompatModels(String defaultOwner) {
        try {
            OaiCompatModelList response = restClient.get()
                    .uri("/models")
                    .retrieve()
                    .body(OaiCompatModelList.class);
            if (response == null || response.data == null) return List.of();
            return response.data.stream()
                    .map(m -> new com.dvarahq.core.provider.ModelInfo(
                            m.id, m.ownedBy != null ? m.ownedBy : defaultOwner, m.created))
                    .toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    @Data @JsonIgnoreProperties(ignoreUnknown = true)
    static class OaiCompatModelList {
        private List<OaiCompatModel> data;
    }

    @Data @JsonIgnoreProperties(ignoreUnknown = true)
    static class OaiCompatModel {
        private String id;
        @JsonProperty("owned_by") private String ownedBy;
        private long created;
    }
}