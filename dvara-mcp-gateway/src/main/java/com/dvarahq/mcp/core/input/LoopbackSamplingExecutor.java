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
package com.dvarahq.mcp.core.input;

import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpSamplingOrigin;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Makes a sampling model call by calling this gateway's own {@code POST /v1/chat/completions} with the caller's API key.
 * Going through HTTP, not round the side of it, is the point: the call passes the same servlet filters and
 * pipeline as any {@code /v1} call (the key's scopes, IP rules, rate limit, model allow-list, policy, PII, guardrails,
 * budget, cost record and the {@code GATEWAY_RESPONSE} audit event), and nothing here can forget one.
 *
 * <p>The MCP call's trace id goes as {@code X-Trace-ID}, so the LLM audit event carries the same {@code trace_id} as the
 * MCP events, and its session id as {@code X-Session-Id}, so loop detection counts the model call in the session.
 * {@code metadata.dvara_origin = mcp_sampling} marks it as asked for by a tool server. The call also carries
 * a one-call ticket ({@link McpSamplingTickets}), so the LLM plane's own {@code GATEWAY_RESPONSE} record names the
 * server: the metadata is the caller's to write, the ticket is not.
 */
public class LoopbackSamplingExecutor implements McpSamplingExecutor {

    private static final Logger log = LoggerFactory.getLogger(LoopbackSamplingExecutor.class);

    /** Our own code when the LLM plane could not be reached or answered something that is not a chat completion. */
    static final String UNREACHABLE = "llm_plane_unavailable";

    /** The most of the LLM plane's answer read. A completion bounded by {@code maxTokens} is far smaller. */
    static final int MAX_ANSWER_BYTES = 4 * 1024 * 1024;

    private final HttpClient http;
    private final Supplier<String> baseUrl;
    private final Duration timeout;
    private final McpSamplingTickets tickets;
    private final ObjectMapper json = JsonMapper.instance();

    /**
     * @param baseUrl where the LLM plane is, read at each call (the port is known only once the server has started);
     *                null or blank fails the call
     */
    public LoopbackSamplingExecutor(HttpClient http, Supplier<String> baseUrl, Duration timeout) {
        this(http, baseUrl, timeout, null);
    }

    /**
     * @param tickets where each call's ticket is issued, so the LLM plane's record names the server that asked;
     * null sends none
     */
    public LoopbackSamplingExecutor(HttpClient http, Supplier<String> baseUrl, Duration timeout,
                                    McpSamplingTickets tickets) {
        this.http = http;
        this.baseUrl = baseUrl;
        this.timeout = timeout;
        this.tickets = tickets;
    }

    /** The server, the request it asked on, and the task, for the LLM plane's record. */
    static McpSamplingOrigin originOf(McpRequest request) {
        String tool = request.getToolName() != null ? request.getToolName() : request.getTaskToolName();
        return new McpSamplingOrigin(request.getWorkspaceId(), request.getServerId(), request.getOperation(), tool,
                request.getTaskRef());
    }

    /**
     * The call's metadata with the tool call's own tags as {@code metadata.tags}, which the LLM plane records on
     * the cost row and checks against tag caps. The session travels as {@code X-Session-Id} and the end user as
     * {@code user}, so only the caller's own tags are added here.
     */
    static Map<String, Object> withTags(Map<String, Object> metadata, McpRequest request) {
        if (request.getAttribution() == null || request.getAttribution().tags().isEmpty()) {
            return metadata;
        }
        Map<String, Object> out = new LinkedHashMap<>(metadata != null ? metadata : Map.of());
        out.put("tags", request.getAttribution().tags());
        return out;
    }

    @Override
    public Outcome complete(McpRequest request, Call call) {
        String base = baseUrl.get();
        if (base == null || base.isBlank()) {
            return Outcome.failed(0, UNREACHABLE, "The gateway does not know where its LLM plane is.");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", call.model());
        body.put("messages", call.messages());
        body.put("max_tokens", call.maxTokens());
        if (call.temperature() != null) {
            body.put("temperature", call.temperature());
        }
        if (call.stop() != null && !call.stop().isEmpty()) {
            body.put("stop", call.stop());
        }
        if (!call.tools().isEmpty()) {
            body.put("tools", call.tools());
            if (call.toolChoice() != null) {
                body.put("tool_choice", call.toolChoice());
            }
        }
        body.put("stream", false);
        body.put("metadata", withTags(call.metadata(), request));
        // The tool call's end user, as the chat request's user field, so the model call a server asked for is
        // costed to the same customer as the tool call that asked.
        if (request.getAttribution() != null && request.getAttribution().endUser() != null) {
            body.put("user", request.getAttribution().endUser());
        }
        HttpResponse<byte[]> answer;
        String ticket = tickets != null ? tickets.issue(originOf(request)) : null;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(trim(base) + "/v1/chat/completions"))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + request.getApiKey())
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
            if (request.getTraceId() != null) {
                builder.header("X-Trace-ID", request.getTraceId());
            }
            if (request.getSessionId() != null) {
                builder.header("X-Session-Id", request.getSessionId());
            }
            if (ticket != null) {
                builder.header(McpSamplingTickets.HEADER, ticket);
            }
            answer = http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.failed(0, UNREACHABLE, "The model call was interrupted.");
        } catch (IOException | RuntimeException e) {
            // Never the key: the exception names only the URL.
            log.warn("Sampling model call for MCP server '{}' could not reach the LLM plane at {}: {}",
                    request.getServerId(), base, e.toString());
            return Outcome.failed(0, UNREACHABLE, "The gateway could not reach its LLM plane.");
        } finally {
            if (ticket != null) {
                tickets.close(ticket);
            }
        }
        return read(answer.statusCode(), answer.body());
    }

    /** The LLM plane's answer as an {@link Outcome}. */
    Outcome read(int status, byte[] raw) {
        Map<String, Object> answer = parse(raw);
        if (status != 200) {
            Map<?, ?> error = answer != null && answer.get("error") instanceof Map<?, ?> e ? e : Map.of();
            String code = error.get("code") instanceof String c ? c
                    : error.get("type") instanceof String t ? t : "http_" + status;
            String message = error.get("message") instanceof String m ? m : "The LLM plane answered HTTP " + status + ".";
            return Outcome.failed(status, code, message);
        }
        Map<?, ?> choice = answer != null && answer.get("choices") instanceof List<?> choices && !choices.isEmpty()
                && choices.get(0) instanceof Map<?, ?> c ? c : null;
        Map<?, ?> message = choice != null && choice.get("message") instanceof Map<?, ?> m ? m : null;
        List<Map<String, Object>> toolUses = message != null ? toolUses(message.get("tool_calls")) : null;
        if (message != null && message.get("tool_calls") instanceof List<?> calls && !calls.isEmpty()
                && toolUses == null) {
            return Outcome.failed(502, UNREACHABLE,
                    "The model asked for a tool call whose arguments are not a JSON object.");
        }
        String text = message != null && message.get("content") instanceof String t ? t : null;
        if (message == null || (text == null && (toolUses == null || toolUses.isEmpty()))) {
            return Outcome.failed(502, UNREACHABLE, "The LLM plane's answer had no text to return to the server.");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("role", "assistant");
        if (toolUses != null && !toolUses.isEmpty()) {
            // "content: SamplingContent | SamplingContent[]": the model's text, if any, then each tool call.
            List<Map<String, Object>> blocks = new java.util.ArrayList<>();
            if (text != null && !text.isEmpty()) {
                blocks.add(Map.of("type", "text", "text", text));
            }
            blocks.addAll(toolUses);
            result.put("content", blocks);
        } else {
            result.put("content", Map.of("type", "text", "text", text));
        }
        result.put("model", answer.get("model") instanceof String m ? m : "");
        result.put("stopReason", stopReason(choice.get("finish_reason")));
        Integer tokens = answer.get("usage") instanceof Map<?, ?> usage && usage.get("total_tokens") instanceof Number n
                ? n.intValue() : null;
        return new Outcome(status, result, null, null, tokens);
    }

    /**
     * A chat completion's {@code tool_calls} as sampling {@code tool_use} blocks ({@code id}, {@code name},
     * {@code input}); empty when there are none, null when one is not well formed (no id or name, or arguments that are
     * not a JSON object).
     */
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> toolUses(Object toolCalls) {
        if (!(toolCalls instanceof List<?> calls) || calls.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> blocks = new java.util.ArrayList<>();
        for (Object c : calls) {
            if (!(c instanceof Map<?, ?> call) || !(call.get("id") instanceof String id)
                    || !(call.get("function") instanceof Map<?, ?> function)
                    || !(function.get("name") instanceof String name)) {
                return null;
            }
            Map<String, Object> input;
            Object arguments = function.get("arguments");
            if (arguments == null || (arguments instanceof String a && a.isBlank())) {
                input = new LinkedHashMap<>();
            } else if (arguments instanceof String a) {
                try {
                    Object parsed = json.readValue(a, Object.class);
                    if (!(parsed instanceof Map<?, ?>)) {
                        return null;
                    }
                    input = (Map<String, Object>) parsed;
                } catch (IOException | RuntimeException e) {
                    return null;
                }
            } else if (arguments instanceof Map<?, ?> m) {
                input = (Map<String, Object>) m;
            } else {
                return null;
            }
            Map<String, Object> block = new LinkedHashMap<>();
            block.put("type", "tool_use");
            block.put("id", id);
            block.put("name", name);
            block.put("input", input);
            blocks.add(block);
        }
        return blocks;
    }

    /** A chat completion's {@code finish_reason} as a sampling {@code stopReason}. */
    static String stopReason(Object finishReason) {
        if (!(finishReason instanceof String reason)) {
            return "endTurn";
        }
        return switch (reason) {
            case "stop" -> "endTurn";
            case "length" -> "maxTokens";
            case "tool_calls" -> "toolUse";
            // The spec allows other values: "implementations MAY provide their own arbitrary values".
            default -> reason;
        };
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(byte[] raw) {
        if (raw == null || raw.length == 0 || raw.length > MAX_ANSWER_BYTES) {
            return null;
        }
        try {
            return json.readValue(raw, Map.class);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static String trim(String base) {
        return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }
}
