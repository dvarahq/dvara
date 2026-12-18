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
import com.fasterxml.jackson.core.JsonProcessingException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A server's {@code sampling/createMessage} params, checked and turned into chat messages. The gateway answers
 * only what it can answer without giving the server more than the workspace allows:
 * <ul>
 *   <li>tool use only where the workspace allows it: "Clients MUST declare support for tool use via the
 *       {@code sampling.tools} capability", and the gateway declares it only then. Elsewhere {@code tools} or
 *       {@code toolChoice} is refused ({@value #TOOLS}). Where it is allowed, the tools become the chat call's tools,
 *       the server's earlier {@code tool_use} and {@code tool_result} blocks become assistant tool calls and tool
 *       messages, and the gateway checks each tool and each tool call (not here: {@code McpInputRequestFilter});</li>
 *   <li>no other context: {@code includeContext} other than {@code none} is refused ({@value #CONTEXT});</li>
 *   <li>text only, besides tool use: image and audio are refused ({@value #CONTENT});</li>
 *   <li>{@code maxTokens} is "required" and the client "MUST respect" it: missing or not positive is refused
 *       ({@value #MAX_TOKENS}), and more than the fleet bound is lowered to it.</li>
 * </ul>
 * {@code modelPreferences} is read only for its hint names, which are recorded and never used to pick the model.
 *
 * @param refusal     why it cannot be answered, or null
 * @param messages    the chat messages, system prompt first; with tool use, assistant messages may carry
 *                    {@code tool_calls} and tool results are {@code tool} messages
 * @param maxTokens   the bounded {@code maxTokens}
 * @param temperature the server's temperature, or null
 * @param stop        the server's {@code stopSequences} (strings only), or null
 * @param modelHints  the hint names, at most eight, each cut to 128 characters
 * @param toolNames   the names of the tools the server offers, in its order; empty without tool use
 * @param tools       those tools as chat-call tools ({@code type: function}); empty without tool use
 * @param toolChoice  the chat call's {@code tool_choice} ({@code auto}, {@code required} or {@code none}), or null
 */
record McpSamplingRequest(String refusal, List<Map<String, Object>> messages, int maxTokens, Double temperature,
                          List<String> stop, List<String> modelHints, List<String> toolNames,
                          List<Map<String, Object>> tools, String toolChoice) {

    static final String INVALID = "request_invalid";
    static final String TOOLS = "tools_not_permitted";
    static final String CONTEXT = "include_context_refused";
    static final String CONTENT = "content_not_supported";
    static final String MAX_TOKENS = "max_tokens_invalid";

    private static final int MAX_HINTS = 8;
    /** The most tools one sampling request may offer. */
    static final int MAX_TOOLS = 64;
    /** The longest tool name taken, as the MCP tool name rules allow. */
    private static final int MAX_TOOL_NAME = 128;

    boolean refused() {
        return refusal != null;
    }

    boolean usesTools() {
        return !toolNames.isEmpty();
    }

    private static McpSamplingRequest refuse(String reason, List<String> hints) {
        return new McpSamplingRequest(reason, List.of(), 0, null, null, hints, List.of(), List.of(), null);
    }

    /** Without tool use: a request with tools is refused. */
    static McpSamplingRequest of(Object inputRequest, int maxTokensCap) {
        return of(inputRequest, maxTokensCap, false);
    }

    /**
     * @param inputRequest one entry of {@code inputRequests}: {@code {method, params}}
     * @param maxTokensCap the fleet bound on {@code maxTokens}
     * @param toolsAllowed whether the workspace lets the model use the server's tools
     */
    static McpSamplingRequest of(Object inputRequest, int maxTokensCap, boolean toolsAllowed) {
        Map<?, ?> params = inputRequest instanceof Map<?, ?> r && r.get("params") instanceof Map<?, ?> p ? p : null;
        if (params == null) {
            return refuse(INVALID, List.of());
        }
        List<String> hints = hints(params.get("modelPreferences"));
        boolean asksForTools = params.containsKey("tools") || params.containsKey("toolChoice");
        if (asksForTools && !toolsAllowed) {
            return refuse(TOOLS, hints);
        }
        Object context = params.get("includeContext");
        if (context != null && !"none".equals(context)) {
            return refuse(CONTEXT, hints);
        }
        if (!(params.get("maxTokens") instanceof Number n) || n.doubleValue() != Math.floor(n.doubleValue())
                || n.longValue() < 1) {
            return refuse(MAX_TOKENS, hints);
        }
        int maxTokens = (int) Math.min(n.longValue(), Math.max(1, maxTokensCap));

        List<String> toolNames = new ArrayList<>();
        List<Map<String, Object>> tools = new ArrayList<>();
        String toolChoice = null;
        if (asksForTools) {
            if (!readTools(params.get("tools"), toolNames, tools)) {
                return refuse(INVALID, hints);
            }
            if (params.get("toolChoice") != null) {
                toolChoice = toolChoice(params.get("toolChoice"));
                if (toolChoice == null) {
                    return refuse(INVALID, hints);
                }
            }
        }

        List<Map<String, Object>> messages = new ArrayList<>();
        if (params.get("systemPrompt") instanceof String system && !system.isEmpty()) {
            messages.add(message("system", system));
        } else if (params.get("systemPrompt") != null && !(params.get("systemPrompt") instanceof String)) {
            return refuse(INVALID, hints);
        }
        if (!(params.get("messages") instanceof List<?> list) || list.isEmpty()) {
            return refuse(INVALID, hints);
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m) || !(m.get("role") instanceof String role)
                    || !("user".equals(role) || "assistant".equals(role))) {
                return refuse(INVALID, hints);
            }
            if (toolsAllowed && hasToolBlocks(m.get("content"))) {
                String reason = toolMessages(role, m.get("content"), messages);
                if (reason != null) {
                    return refuse(reason, hints);
                }
                continue;
            }
            String text = text(m.get("content"));
            if (text == null) {
                return refuse(CONTENT, hints);
            }
            messages.add(message(role, text));
        }

        Double temperature = params.get("temperature") instanceof Number t ? t.doubleValue() : null;
        List<String> stop = null;
        if (params.get("stopSequences") instanceof List<?> sequences) {
            stop = new ArrayList<>();
            for (Object s : sequences) {
                if (s instanceof String str) {
                    stop.add(str);
                }
            }
        }
        return new McpSamplingRequest(null, messages, maxTokens, temperature, stop, hints, List.copyOf(toolNames),
                List.copyOf(tools), toolChoice);
    }

    /**
     * The server's tools as chat-call tools: each needs a name and an {@code inputSchema} object; at most
     * {@value #MAX_TOOLS}, no name twice. False when they are not well formed.
     */
    private static boolean readTools(Object value, List<String> names, List<Map<String, Object>> tools) {
        if (!(value instanceof List<?> list) || list.isEmpty() || list.size() > MAX_TOOLS) {
            return false;
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> tool) || !(tool.get("name") instanceof String name) || name.isBlank()
                    || name.length() > MAX_TOOL_NAME || names.contains(name)
                    || !(tool.get("inputSchema") instanceof Map<?, ?> schema)) {
                return false;
            }
            names.add(name);
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", name);
            if (tool.get("description") instanceof String description) {
                function.put("description", description);
            }
            function.put("parameters", schema);
            Map<String, Object> chatTool = new LinkedHashMap<>();
            chatTool.put("type", "function");
            chatTool.put("function", function);
            tools.add(chatTool);
        }
        return true;
    }

    /** {@code toolChoice.mode} as a chat call's {@code tool_choice}; null when it is not one the spec names. */
    private static String toolChoice(Object value) {
        if (!(value instanceof Map<?, ?> choice)) {
            return null;
        }
        Object mode = choice.get("mode");
        if (mode == null) {
            return "auto";
        }
        return "auto".equals(mode) || "required".equals(mode) || "none".equals(mode) ? (String) mode : null;
    }

    private static boolean hasToolBlocks(Object content) {
        if (content instanceof Map<?, ?> block) {
            return "tool_use".equals(block.get("type")) || "tool_result".equals(block.get("type"));
        }
        if (content instanceof List<?> blocks) {
            for (Object b : blocks) {
                if (hasToolBlocks(b instanceof List<?> ? null : b)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * A message holding tool blocks as chat messages: an assistant's text and {@code tool_use} blocks become one
     * assistant message with {@code tool_calls}; a user's {@code tool_result} blocks become one {@code tool} message
     * each, followed by its text if any. Returns why it cannot be read, or null.
     */
    private static String toolMessages(String role, Object content, List<Map<String, Object>> out) {
        List<?> blocks = content instanceof List<?> l ? l : List.of(content);
        StringBuilder text = new StringBuilder();
        List<Map<String, Object>> toolCalls = new ArrayList<>();
        List<Map<String, Object>> toolResults = new ArrayList<>();
        for (Object b : blocks) {
            if (!(b instanceof Map<?, ?> block) || !(block.get("type") instanceof String type)) {
                return INVALID;
            }
            switch (type) {
                case "text" -> {
                    if (!(block.get("text") instanceof String t)) {
                        return INVALID;
                    }
                    if (!text.isEmpty()) {
                        text.append('\n');
                    }
                    text.append(t);
                }
                case "tool_use" -> {
                    if (!"assistant".equals(role) || !(block.get("id") instanceof String id)
                            || !(block.get("name") instanceof String name)) {
                        return INVALID;
                    }
                    Object input = block.get("input") instanceof Map<?, ?> i ? i : Map.of();
                    String arguments;
                    try {
                        arguments = JsonMapper.instance().writeValueAsString(input);
                    } catch (JsonProcessingException e) {
                        return INVALID;
                    }
                    Map<String, Object> function = new LinkedHashMap<>();
                    function.put("name", name);
                    function.put("arguments", arguments);
                    Map<String, Object> call = new LinkedHashMap<>();
                    call.put("id", id);
                    call.put("type", "function");
                    call.put("function", function);
                    toolCalls.add(call);
                }
                case "tool_result" -> {
                    if (!"user".equals(role) || !(block.get("toolUseId") instanceof String id)) {
                        return INVALID;
                    }
                    String result = block.get("content") == null ? "" : text(block.get("content"));
                    if (result == null) {
                        return CONTENT;
                    }
                    Map<String, Object> tool = new LinkedHashMap<>();
                    tool.put("role", "tool");
                    tool.put("tool_call_id", id);
                    tool.put("content", Boolean.TRUE.equals(block.get("isError")) ? "Error: " + result : result);
                    toolResults.add(tool);
                }
                default -> {
                    return CONTENT;
                }
            }
        }
        if ("assistant".equals(role)) {
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("role", "assistant");
            message.put("content", text.isEmpty() ? null : text.toString());
            message.put("tool_calls", toolCalls);
            out.add(message);
        } else {
            out.addAll(toolResults);
            if (!text.isEmpty()) {
                out.add(message("user", text.toString()));
            }
        }
        return null;
    }

    /** The text of a content block, or of an array of text blocks joined by newlines; null for anything else. */
    private static String text(Object content) {
        if (content instanceof Map<?, ?> block) {
            return "text".equals(block.get("type")) && block.get("text") instanceof String t ? t : null;
        }
        if (content instanceof List<?> blocks && !blocks.isEmpty()) {
            StringBuilder joined = new StringBuilder();
            for (Object b : blocks) {
                String t = text(b instanceof List<?> ? null : b);
                if (t == null) {
                    return null;
                }
                if (!joined.isEmpty()) {
                    joined.append('\n');
                }
                joined.append(t);
            }
            return joined.toString();
        }
        return null;
    }

    private static Map<String, Object> message(String role, String content) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", role);
        message.put("content", content);
        return message;
    }

    private static List<String> hints(Object preferences) {
        List<String> names = new ArrayList<>();
        if (preferences instanceof Map<?, ?> p && p.get("hints") instanceof List<?> hints) {
            for (Object h : hints) {
                if (names.size() == MAX_HINTS) {
                    break;
                }
                if (h instanceof Map<?, ?> hint && hint.get("name") instanceof String name) {
                    names.add(name.length() > 128 ? name.substring(0, 128) : name);
                }
            }
        }
        return names;
    }
}
