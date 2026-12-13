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
package com.dvarahq.mcp.core.upstream;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * A STDIO MCP server for tests, run in its own JVM. A {@code tools/call} that sends a {@code progressToken} gets
 * a progress notification for a token no request sent, then three for its own ("{@code <tag>} step n"), then its
 * result.
 */
public final class ProgressStdioStub {

    private ProgressStdioStub() {
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        McpJsonMapper json = new JacksonMcpJsonMapperSupplier().get();
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isBlank()) {
                continue;
            }
            Map<String, Object> message = json.readValue(line, Map.class);
            Object id = message.get("id");
            if (id == null) {
                continue;
            }
            Map<String, Object> params = message.get("params") instanceof Map<?, ?> p
                    ? (Map<String, Object>) p : Map.of();
            Object result = switch (String.valueOf(message.get("method"))) {
                case "initialize" -> Map.of("protocolVersion", params.getOrDefault("protocolVersion", "2025-06-18"),
                        "capabilities", Map.of("tools", Map.of()),
                        "serverInfo", Map.of("name", "stdio-stub", "version", "1"));
                case "tools/call" -> {
                    Object token = params.get("_meta") instanceof Map<?, ?> meta ? meta.get("progressToken") : null;
                    Object tag = params.get("arguments") instanceof Map<?, ?> a ? a.get("tag") : null;
                    if (token != null) {
                        out.println(json.writeValueAsString(Map.of("jsonrpc", "2.0",
                                "method", "notifications/progress", "params", Map.of("progressToken", "not-yours",
                                        "progress", 99, "message", "someone else's"))));
                        for (int i = 1; i <= 3; i++) {
                            Thread.sleep(150);
                            out.println(json.writeValueAsString(Map.of("jsonrpc", "2.0",
                                    "method", "notifications/progress", "params", Map.of("progressToken", token,
                                            "progress", i, "total", 3, "message", tag + " step " + i))));
                        }
                    }
                    yield Map.of("content", List.of(Map.of("type", "text", "text", "stdio " + tag)));
                }
                default -> Map.of();
            };
            out.println(json.writeValueAsString(Map.of("jsonrpc", "2.0", "id", id, "result", result)));
        }
    }
}
