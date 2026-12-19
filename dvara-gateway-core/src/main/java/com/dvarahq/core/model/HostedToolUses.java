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
package com.dvarahq.core.model;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The tools a provider ran itself during one Responses API call, read from the output items of its answer:
 * {@code web_search_call}, {@code file_search_call}, {@code code_interpreter_call}, {@code image_generation_call},
 * and {@code mcp_call}, {@code mcp_list_tools} and {@code mcp_approval_request}.
 *
 * <p>Each use is described for the call's audit record by what identifies it, never by what it read or returned:
 * a SHA-256 of a search query, of the code run, of a generated image or of an MCP call's arguments, with the
 * length of the code; the action, the URL a search opened, a server's label and a tool's name as they came.</p>
 */
public final class HostedToolUses {

    /** The output item types a provider-run tool leaves in an answer. */
    public static final Set<String> ITEM_TYPES = Set.of("web_search_call", "file_search_call",
            "code_interpreter_call", "image_generation_call", "mcp_call", "mcp_list_tools", "mcp_approval_request");

    private HostedToolUses() {
    }

    /** Whether an output item is one a provider-run tool left. */
    public static boolean isUse(JsonNode item) {
        return item != null && ITEM_TYPES.contains(item.path("type").asText(""));
    }

    /** Each provider-run use in an answer's {@code output}, in order; empty for none. */
    public static List<Map<String, Object>> read(JsonNode output) {
        List<Map<String, Object>> uses = new ArrayList<>();
        if (output == null || !output.isArray()) {
            return uses;
        }
        for (JsonNode item : output) {
            if (isUse(item)) {
                uses.add(describe(item));
            }
        }
        return uses;
    }

    /** How many uses of each item type, in the order the types first appear; empty for none. */
    public static Map<String, Integer> counts(List<Map<String, Object>> uses) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Map<String, Object> use : uses) {
            counts.merge(String.valueOf(use.get("type")), 1, Integer::sum);
        }
        return counts;
    }

    /** The audit fields of one use: its type, its id and status, and what identifies it. */
    public static Map<String, Object> describe(JsonNode item) {
        Map<String, Object> use = new LinkedHashMap<>();
        String type = item.path("type").asText("");
        use.put("type", type);
        putText(use, "id", item.path("id"));
        putText(use, "status", item.path("status"));
        switch (type) {
            case "web_search_call" -> {
                JsonNode action = item.path("action");
                putText(use, "action", action.path("type"));
                if (action.hasNonNull("query")) {
                    use.put("query_sha256", sha256(action.path("query").asText("")));
                }
                putText(use, "url", action.path("url"));
                if (action.path("sources").isArray()) {
                    use.put("sources", action.path("sources").size());
                }
            }
            case "file_search_call" -> {
                List<String> queries = new ArrayList<>();
                for (JsonNode q : item.path("queries")) {
                    queries.add(sha256(q.asText("")));
                }
                use.put("queries_sha256", queries);
                if (item.path("results").isArray()) {
                    use.put("results", item.path("results").size());
                }
            }
            case "code_interpreter_call" -> {
                String code = item.path("code").asText("");
                use.put("code_sha256", sha256(code));
                use.put("code_length", code.length());
                putText(use, "container_id", item.path("container_id"));
            }
            case "image_generation_call" -> {
                if (item.hasNonNull("result")) {
                    use.put("result_sha256", sha256(item.path("result").asText("")));
                }
            }
            case "mcp_call", "mcp_approval_request" -> {
                putText(use, "server_label", item.path("server_label"));
                putText(use, "name", item.path("name"));
                if (item.hasNonNull("arguments")) {
                    JsonNode args = item.path("arguments");
                    use.put("args_hash", sha256(args.isTextual() ? args.asText() : args.toString()));
                }
                if (item.hasNonNull("error")) {
                    use.put("error", true);
                }
            }
            case "mcp_list_tools" -> {
                putText(use, "server_label", item.path("server_label"));
                if (item.path("tools").isArray()) {
                    use.put("tools", item.path("tools").size());
                }
            }
            default -> { }
        }
        return use;
    }

    private static void putText(Map<String, Object> map, String key, JsonNode value) {
        if (value != null && value.isValueNode() && !value.isNull()) {
            String text = value.asText("");
            if (!text.isEmpty()) {
                map.put(key, text);
            }
        }
    }

    private static String sha256(String s) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }
}
