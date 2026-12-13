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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A server's {@code sampling/createMessage} params, checked and turned into chat messages. The gateway answers
 * only what it can answer without giving the server more than the workspace allows:
 * <ul>
 *   <li>no tool use: "Clients MUST declare support for tool use via the {@code sampling.tools} capability", and the
 *       gateway never does, so {@code tools} or {@code toolChoice} is refused ({@value #TOOLS});</li>
 *   <li>no other context: {@code includeContext} other than {@code none} is refused ({@value #CONTEXT});</li>
 *   <li>text only: image, audio, tool use and tool results are refused ({@value #CONTENT});</li>
 *   <li>{@code maxTokens} is "required" and the client "MUST respect" it: missing or not positive is refused
 *       ({@value #MAX_TOKENS}), and more than the fleet bound is lowered to it.</li>
 * </ul>
 * {@code modelPreferences} is read only for its hint names, which are recorded and never used to pick the model.
 *
 * @param refusal     why it cannot be answered, or null
 * @param messages    the chat messages, system prompt first
 * @param maxTokens   the bounded {@code maxTokens}
 * @param temperature the server's temperature, or null
 * @param stop        the server's {@code stopSequences} (strings only), or null
 * @param modelHints  the hint names, at most eight, each cut to 128 characters
 */
record McpSamplingRequest(String refusal, List<Map<String, Object>> messages, int maxTokens, Double temperature,
                          List<String> stop, List<String> modelHints) {

    static final String INVALID = "request_invalid";
    static final String TOOLS = "tools_not_permitted";
    static final String CONTEXT = "include_context_refused";
    static final String CONTENT = "content_not_supported";
    static final String MAX_TOKENS = "max_tokens_invalid";

    private static final int MAX_HINTS = 8;

    boolean refused() {
        return refusal != null;
    }

    private static McpSamplingRequest refuse(String reason, List<String> hints) {
        return new McpSamplingRequest(reason, List.of(), 0, null, null, hints);
    }

    /**
     * @param inputRequest one entry of {@code inputRequests}: {@code {method, params}}
     * @param maxTokensCap the fleet bound on {@code maxTokens}
     */
    static McpSamplingRequest of(Object inputRequest, int maxTokensCap) {
        Map<?, ?> params = inputRequest instanceof Map<?, ?> r && r.get("params") instanceof Map<?, ?> p ? p : null;
        if (params == null) {
            return refuse(INVALID, List.of());
        }
        List<String> hints = hints(params.get("modelPreferences"));
        if (params.containsKey("tools") || params.containsKey("toolChoice")) {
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
        return new McpSamplingRequest(null, messages, maxTokens, temperature, stop, hints);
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
