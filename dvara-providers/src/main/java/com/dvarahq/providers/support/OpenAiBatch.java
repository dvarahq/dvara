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
package com.dvarahq.providers.support;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.ResponseFormat;
import com.dvarahq.core.model.ToolCall;
import com.dvarahq.core.model.ToolDefinition;
import com.dvarahq.core.util.JsonMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The OpenAI Batch API's shapes, for a provider whose own batch API looks different.
 *
 * <p>Such a provider reads the caller's input file (one OpenAI request per line, {@code custom_id} and a
 * {@code /v1/chat/completions} {@code body}), translates each request into its own, and gives back OpenAI's file
 * and batch objects and OpenAI's output lines. The cost of a batch is booked from those output lines, so a
 * successful line carries the chat completion with its {@code usage} and its {@code model}.
 */
public final class OpenAiBatch {

    /** The one endpoint a translated batch serves. */
    public static final String CHAT_COMPLETIONS = "/v1/chat/completions";
    /** The window OpenAI's batch object names. Both providers that translate finish within a day or expire. */
    public static final String COMPLETION_WINDOW = "24h";

    private static final ObjectMapper JSON = JsonMapper.instance();

    private OpenAiBatch() {
    }

    /** One request of an input file: its {@code custom_id}, its line number from 1 and its chat request. */
    public record Line(int number, String customId, ChatRequest request) {
    }

    /**
     * Reads an input file. Blank lines are skipped; every other line must be an OpenAI batch request for
     * {@code /v1/chat/completions} with a unique {@code custom_id}. A line that is not is refused, naming it.
     *
     * @param provider the provider's name, for the error messages
     * @throws GatewayException {@code INVALID_REQUEST} or {@code UNSUPPORTED_CAPABILITY} naming the line
     */
    public static List<Line> read(byte[] content, String provider) {
        List<Line> lines = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        int number = 0;
        for (String text : new String(content, StandardCharsets.UTF_8).split("\n", -1)) {
            number++;
            if (text.isBlank()) {
                continue;
            }
            JsonNode node;
            try {
                node = JSON.readTree(text);
            } catch (Exception e) {
                node = null;
            }
            if (node == null || !node.isObject()) {
                throw refused(number, null, "INVALID_REQUEST", "is not a JSON object.");
            }
            String customId = node.path("custom_id").isTextual() ? node.get("custom_id").asText() : null;
            if (customId == null || customId.isBlank()) {
                throw refused(number, null, "INVALID_REQUEST", "has no custom_id.");
            }
            if (!ids.add(customId)) {
                throw refused(number, customId, "INVALID_REQUEST", "repeats a custom_id; each must be unique.");
            }
            String method = node.path("method").asText("POST");
            String url = node.path("url").asText(CHAT_COMPLETIONS);
            if (!"POST".equalsIgnoreCase(method) || !CHAT_COMPLETIONS.equals(url)) {
                throw refused(number, customId, "UNSUPPORTED_CAPABILITY", "asks for " + method + " " + url + ". "
                        + provider + " batches serve POST " + CHAT_COMPLETIONS + " only.");
            }
            JsonNode body = node.path("body");
            if (!body.isObject()) {
                throw refused(number, customId, "INVALID_REQUEST", "has no body object.");
            }
            try {
                lines.add(new Line(number, customId, chatRequest(body)));
            } catch (GatewayException e) {
                throw refused(number, customId, e.getCode(), e.getMessage());
            }
        }
        if (lines.isEmpty()) {
            throw new GatewayException("INVALID_REQUEST", "The batch input file holds no requests.");
        }
        return lines;
    }

    private static GatewayException refused(int number, String customId, String code, String reason) {
        String where = customId != null ? "Batch line " + number + " (custom_id " + customId + ")"
                : "Batch line " + number;
        return new GatewayException(code, where + ": " + reason);
    }

    // ---- request ----------------------------------------------------------

    /**
     * A Chat Completions request body as the gateway's request. It reads what a provider's translation uses:
     * the messages with their text and image parts and tool calls, the token limit, sampling, stop sequences,
     * the seed, the user, tools, the tool choice and the response format. A streamed request and more than one
     * choice are refused: a batch line answers once.
     */
    public static ChatRequest chatRequest(JsonNode body) {
        String model = body.path("model").asText(null);
        if (model == null || model.isBlank()) {
            throw new GatewayException("INVALID_REQUEST", "names no model in body.model.");
        }
        if (body.path("stream").asBoolean(false)) {
            throw new GatewayException("INVALID_REQUEST", "asks for a stream; a batch request is not streamed.");
        }
        if (body.hasNonNull("n") && body.get("n").asInt() != 1) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY", "asks for n other than 1; one choice is returned.");
        }
        JsonNode messages = body.path("messages");
        if (!messages.isArray() || messages.isEmpty()) {
            throw new GatewayException("INVALID_REQUEST", "has no messages.");
        }
        List<MultimodalMessage> out = new ArrayList<>();
        for (JsonNode m : messages) {
            out.add(MultimodalMessage.builder()
                    .role(m.path("role").asText(null))
                    .content(content(m.get("content")))
                    .toolCalls(toolCalls(m.get("tool_calls")))
                    .toolCallId(m.path("tool_call_id").asText(null))
                    .name(m.path("name").asText(null))
                    .build());
        }
        Integer maxTokens = intOrNull(body, "max_completion_tokens");
        if (maxTokens == null) {
            maxTokens = intOrNull(body, "max_tokens");
        }
        return ChatRequest.builder()
                .model(model)
                .messages(out)
                .maxTokens(maxTokens)
                .temperature(doubleOrNull(body, "temperature"))
                .topP(doubleOrNull(body, "top_p"))
                .frequencyPenalty(doubleOrNull(body, "frequency_penalty"))
                .presencePenalty(doubleOrNull(body, "presence_penalty"))
                .stop(stop(body.get("stop")))
                .seed(body.hasNonNull("seed") ? body.get("seed").asLong() : null)
                .user(body.hasNonNull("user") && !body.get("user").asText().isBlank() ? body.get("user").asText() : null)
                .responseFormat(responseFormat(body.get("response_format")))
                .tools(tools(body.get("tools")))
                .toolChoice(body.hasNonNull("tool_choice") ? JSON.convertValue(body.get("tool_choice"), Object.class) : null)
                .parallelToolCalls(body.hasNonNull("parallel_tool_calls") ? body.get("parallel_tool_calls").asBoolean() : null)
                .reasoningEffort(body.hasNonNull("reasoning_effort") ? body.get("reasoning_effort").asText() : null)
                .build();
    }

    private static List<ContentBlock> content(JsonNode content) {
        if (content == null || content.isNull()) {
            return List.of(new ContentBlock.TextBlock(""));
        }
        if (content.isTextual()) {
            return List.of(new ContentBlock.TextBlock(content.asText()));
        }
        if (!content.isArray()) {
            throw new GatewayException("INVALID_REQUEST", "has content that is neither a string nor an array of parts.");
        }
        List<ContentBlock> blocks = new ArrayList<>();
        for (JsonNode part : content) {
            String type = part.path("type").asText("");
            switch (type) {
                case "text" -> blocks.add(new ContentBlock.TextBlock(part.path("text").asText("")));
                case "image_url" -> blocks.add(image(part));
                default -> throw new GatewayException("UNSUPPORTED_CAPABILITY",
                        "has a " + type + " content part; text and image_url parts are supported.");
            }
        }
        return blocks;
    }

    private static ContentBlock image(JsonNode part) {
        JsonNode imageUrl = part.path("image_url");
        String url = imageUrl.isTextual() ? imageUrl.asText() : imageUrl.path("url").asText(null);
        String detail = imageUrl.path("detail").asText(null);
        if (url == null || url.isBlank()) {
            throw new GatewayException("INVALID_REQUEST", "has an image_url part with no url.");
        }
        if (url.startsWith("data:")) {
            int comma = url.indexOf(',');
            if (comma < 0) {
                throw new GatewayException("INVALID_REQUEST", "has a malformed data: image URL.");
            }
            String meta = url.substring(5, comma);
            String mediaType = meta.contains(";") ? meta.substring(0, meta.indexOf(';')) : meta;
            return new ContentBlock.ImageBlock(mediaType.isBlank() ? "image/jpeg" : mediaType,
                    url.substring(comma + 1), detail);
        }
        return new ContentBlock.ImageBlock(ContentBlock.ImageBlock.URL_MEDIA_TYPE, url, detail);
    }

    private static List<ToolCall> toolCalls(JsonNode calls) {
        if (calls == null || !calls.isArray() || calls.isEmpty()) {
            return null;
        }
        List<ToolCall> out = new ArrayList<>();
        for (JsonNode c : calls) {
            out.add(ToolCall.builder()
                    .id(c.path("id").asText(null))
                    .name(c.path("function").path("name").asText(null))
                    .arguments(c.path("function").path("arguments").asText(null))
                    .build());
        }
        return out;
    }

    private static List<String> stop(JsonNode stop) {
        if (stop == null || stop.isNull()) {
            return null;
        }
        if (stop.isTextual()) {
            return List.of(stop.asText());
        }
        if (stop.isArray()) {
            List<String> out = new ArrayList<>();
            stop.forEach(s -> out.add(s.asText()));
            return out.isEmpty() ? null : out;
        }
        throw new GatewayException("INVALID_REQUEST", "has a stop that is neither a string nor an array of strings.");
    }

    @SuppressWarnings("unchecked")
    private static ResponseFormat responseFormat(JsonNode format) {
        if (format == null || format.isNull()) {
            return null;
        }
        String type = format.path("type").asText("");
        return switch (type) {
            case "text" -> new ResponseFormat.Text();
            case "json_object" -> new ResponseFormat.JsonObject();
            case "json_schema" -> {
                JsonNode js = format.path("json_schema");
                if (!js.path("schema").isObject()) {
                    throw new GatewayException("INVALID_REQUEST", "has a json_schema response_format with no schema.");
                }
                yield new ResponseFormat.JsonSchema(js.path("name").asText("response"),
                        JSON.convertValue(js.get("schema"), Map.class), js.path("strict").asBoolean(false));
            }
            default -> throw new GatewayException("INVALID_REQUEST", "has an unknown response_format type: " + type);
        };
    }

    @SuppressWarnings("unchecked")
    private static List<ToolDefinition> tools(JsonNode tools) {
        if (tools == null || !tools.isArray() || tools.isEmpty()) {
            return null;
        }
        List<ToolDefinition> out = new ArrayList<>();
        for (JsonNode t : tools) {
            String type = t.path("type").asText("function");
            JsonNode fn = t.path("function");
            if (!"function".equals(type) || !fn.isObject()) {
                throw new GatewayException("UNSUPPORTED_CAPABILITY",
                        "has a " + type + " tool; batches to this provider take function tools only.");
            }
            out.add(ToolDefinition.builder()
                    .name(fn.path("name").asText(null))
                    .description(fn.path("description").asText(null))
                    .parameters(fn.path("parameters").isObject() ? JSON.convertValue(fn.get("parameters"), Map.class) : null)
                    .build());
        }
        return out;
    }

    private static Integer intOrNull(JsonNode body, String field) {
        return body.hasNonNull(field) ? body.get(field).asInt() : null;
    }

    private static Double doubleOrNull(JsonNode body, String field) {
        return body.hasNonNull(field) ? body.get(field).asDouble() : null;
    }

    // ---- output -----------------------------------------------------------

    /** A response as OpenAI's chat completion, with its usage when the provider reported it. */
    public static ObjectNode chatCompletion(ChatResponse response) {
        ObjectNode out = JSON.createObjectNode();
        out.put("id", response.getId());
        out.put("object", "chat.completion");
        out.put("created", response.getCreated());
        out.put("model", response.getModel());
        ArrayNode choices = out.putArray("choices");
        if (response.getChoices() != null) {
            for (ChatResponse.Choice c : response.getChoices()) {
                ObjectNode choice = choices.addObject();
                choice.put("index", c.getIndex());
                ObjectNode message = choice.putObject("message");
                message.put("role", "assistant");
                MultimodalMessage m = c.getMessage();
                String text = m == null || m.getContent() == null ? "" : m.getContent().stream()
                        .filter(b -> b instanceof ContentBlock.TextBlock)
                        .map(ContentBlock::textContent)
                        .collect(Collectors.joining("\n"));
                message.put("content", text);
                if (m != null && m.getToolCalls() != null && !m.getToolCalls().isEmpty()) {
                    ArrayNode calls = message.putArray("tool_calls");
                    for (ToolCall call : m.getToolCalls()) {
                        ObjectNode tc = calls.addObject();
                        tc.put("id", call.getId());
                        tc.put("type", "function");
                        tc.putObject("function").put("name", call.getName()).put("arguments", call.getArguments());
                    }
                }
                choice.put("finish_reason", c.getFinishReason());
            }
        }
        ChatResponse.Usage u = response.getUsage();
        if (u != null) {
            ObjectNode usage = out.putObject("usage");
            usage.put("prompt_tokens", u.getPromptTokens());
            usage.put("completion_tokens", u.getCompletionTokens());
            usage.put("total_tokens", u.getTotalTokens());
            usage.putObject("prompt_tokens_details").put("cached_tokens", u.getCachedInputTokens());
            usage.putObject("completion_tokens_details").put("reasoning_tokens", u.getReasoningTokens());
        }
        return out;
    }

    /** An output line for a request that succeeded. */
    public static String successLine(String customId, ObjectNode completion) {
        ObjectNode line = JSON.createObjectNode();
        line.put("id", requestId());
        line.put("custom_id", customId);
        ObjectNode response = line.putObject("response");
        response.put("status_code", 200);
        response.put("request_id", requestId());
        response.set("body", completion);
        line.putNull("error");
        return line.toString();
    }

    /** An error line for a request the provider refused: its status and an OpenAI error body. */
    public static String refusedLine(String customId, int status, String type, String message) {
        ObjectNode line = JSON.createObjectNode();
        line.put("id", requestId());
        line.put("custom_id", customId);
        ObjectNode response = line.putObject("response");
        response.put("status_code", status);
        response.put("request_id", requestId());
        ObjectNode error = response.putObject("body").putObject("error");
        error.put("message", message);
        error.put("type", type);
        error.putNull("param");
        error.putNull("code");
        line.putNull("error");
        return line.toString();
    }

    /** An error line for a request that never ran: {@code batch_expired} or {@code batch_cancelled}. */
    public static String notRunLine(String customId, String code, String message) {
        ObjectNode line = JSON.createObjectNode();
        line.put("id", requestId());
        line.put("custom_id", customId);
        line.putNull("response");
        ObjectNode error = line.putObject("error");
        error.put("code", code);
        error.put("message", message);
        return line.toString();
    }

    private static String requestId() {
        return "batch_req_" + UUID.randomUUID().toString().replace("-", "");
    }

    /** Lines joined as a JSONL file, each ending in a newline. */
    public static byte[] jsonl(List<String> lines) {
        StringBuilder out = new StringBuilder();
        lines.forEach(l -> out.append(l).append('\n'));
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    // ---- objects ----------------------------------------------------------

    /** OpenAI's file object for a batch input file. */
    public static ObjectNode fileObject(String id, String filename, long bytes, Instant createdAt, Instant expiresAt) {
        ObjectNode file = JSON.createObjectNode();
        file.put("id", id);
        file.put("object", "file");
        file.put("bytes", bytes);
        file.put("created_at", createdAt.getEpochSecond());
        if (expiresAt != null) {
            file.put("expires_at", expiresAt.getEpochSecond());
        }
        file.put("filename", filename);
        file.put("purpose", "batch");
        file.put("status", "processed");
        return file;
    }

    /**
     * OpenAI's batch object with the fields every translation sets; the caller adds the times, the counts and
     * the file ids it knows.
     */
    public static ObjectNode batchObject(String id, String status, String inputFileId) {
        ObjectNode batch = JSON.createObjectNode();
        batch.put("id", id);
        batch.put("object", "batch");
        batch.put("endpoint", CHAT_COMPLETIONS);
        batch.putNull("errors");
        batch.put("input_file_id", inputFileId);
        batch.put("completion_window", COMPLETION_WINDOW);
        batch.put("status", status);
        batch.putNull("output_file_id");
        batch.putNull("error_file_id");
        return batch;
    }

    /** Sets {@code request_counts}. */
    public static void requestCounts(ObjectNode batch, long total, long completed, long failed) {
        batch.putObject("request_counts").put("total", total).put("completed", completed).put("failed", failed);
    }

    /** Sets a time field as seconds since the epoch, or leaves it out when the time is null. */
    public static void time(ObjectNode batch, String field, Instant at) {
        if (at != null) {
            batch.put(field, at.getEpochSecond());
        }
    }

    /** A provider's RFC 3339 timestamp, or null when it is absent or unreadable. */
    public static Instant instant(JsonNode node) {
        if (node == null || !node.isTextual() || node.asText().isBlank()) {
            return null;
        }
        try {
            return Instant.parse(node.asText());
        } catch (Exception e) {
            try {
                return java.time.OffsetDateTime.parse(node.asText()).toInstant();
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    /**
     * The submit body's {@code input_file_id}, checked: the batch must be for {@code /v1/chat/completions}.
     *
     * @throws GatewayException {@code INVALID_REQUEST} when there is no input file id or the endpoint is another
     */
    public static String inputFileId(JsonNode submit, String provider) {
        String endpoint = submit.path("endpoint").asText(CHAT_COMPLETIONS);
        if (!CHAT_COMPLETIONS.equals(endpoint)) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY", provider + " batches serve " + CHAT_COMPLETIONS
                    + " only, not " + endpoint + ".");
        }
        String id = submit.path("input_file_id").asText(null);
        if (id == null || id.isBlank()) {
            throw new GatewayException("INVALID_REQUEST", "input_file_id is required");
        }
        return id;
    }

    /** Parses a submit body. */
    public static JsonNode parse(String json) {
        try {
            JsonNode node = JSON.readTree(json);
            if (node == null || !node.isObject()) {
                throw new GatewayException("INVALID_REQUEST", "The batch request must be a JSON object.");
            }
            return node;
        } catch (GatewayException e) {
            throw e;
        } catch (Exception e) {
            throw new GatewayException("INVALID_REQUEST", "The batch request is not valid JSON.");
        }
    }
}
