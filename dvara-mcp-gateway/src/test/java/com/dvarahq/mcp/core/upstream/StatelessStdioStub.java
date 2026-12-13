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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A STDIO MCP server for tests, run in its own JVM: {@code java -cp ... StatelessStdioStub <mode> <log> [tasks]}.
 * Every line it reads is appended to {@code <log>}, after a {@code START <pid>} line, so a test can see what the
 * gateway sent and how many processes it started.
 * <ul>
 *   <li>{@code modern}: speaks only 2026-07-28. Each request must carry the revision and client capabilities in
 *       {@code _meta}; {@code initialize} is refused. {@code tasks} declares the Tasks extension.</li>
 *   <li>{@code dual}: 2026-07-28 for a request with that {@code _meta}, a handshake revision after {@code initialize}.</li>
 *   <li>{@code legacy}: a handshake revision only. A request before {@code initialize} gets {@code -32601}.</li>
 *   <li>{@code silent}: a handshake revision only. A request before {@code initialize} gets no answer.</li>
 * </ul>
 * Tools on 2026-07-28: {@code echo}; {@code ask} (MRTR); {@code slow} (a task when the call declares Tasks);
 * {@code progress} (three progress notifications first); {@code big} ({@code size} x's); {@code exit} (the process
 * exits without answering). On a handshake revision a call answers {@code legacy <name>}, except {@code exit}, which
 * exits as well.
 */
public final class StatelessStdioStub {

    static final String MODERN = "2026-07-28";
    static final String TASKS = "io.modelcontextprotocol/tasks";
    private static final McpJsonMapper JSON = new JacksonMcpJsonMapperSupplier().get();

    private StatelessStdioStub() {
    }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        Path log = Path.of(args[1]);
        boolean tasks = args.length > 2 && "tasks".equals(args[2]);
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        append(log, "START " + ProcessHandle.current().pid());
        boolean initialized = false;
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isBlank()) {
                continue;
            }
            append(log, line);
            @SuppressWarnings("unchecked")
            Map<String, Object> message = JSON.readValue(line, Map.class);
            Object id = message.get("id");
            String method = String.valueOf(message.get("method"));
            if (id == null) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> params = message.get("params") instanceof Map<?, ?> p
                    ? (Map<String, Object>) p : Map.of();
            Map<?, ?> meta = params.get("_meta") instanceof Map<?, ?> m ? m : Map.of();
            boolean modernRequest = meta.containsKey("io.modelcontextprotocol/protocolVersion");
            if (("modern".equals(mode) || "dual".equals(mode)) && modernRequest) {
                modern(out, id, method, params, meta, "dual".equals(mode), tasks);
                continue;
            }
            if ("modern".equals(mode)) {
                error(out, id, -32601, "This server speaks MCP 2026-07-28 only", null);
                continue;
            }
            if ("initialize".equals(method)) {
                initialized = true;
                out.println(JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", id, "result", Map.of(
                        "protocolVersion", params.getOrDefault("protocolVersion", "2025-06-18"),
                        "capabilities", Map.of("tools", Map.of()),
                        "serverInfo", Map.of("name", "stdio-legacy", "version", "1")))));
            } else if (!initialized) {
                if ("legacy".equals(mode) || "dual".equals(mode)) {
                    error(out, id, -32601, "Method not found", null);
                }
                // silent: no answer before initialize
            } else if ("tools/call".equals(method) && "exit".equals(params.get("name"))) {
                System.exit(3);
            } else if ("tools/call".equals(method)) {
                reply(out, id, Map.of("content", List.of(Map.of("type", "text", "text", "legacy " + params.get("name")))));
            } else if ("tools/list".equals(method)) {
                reply(out, id, Map.of("tools", List.of(Map.of("name", "echo",
                        "inputSchema", Map.of("type", "object")))));
            } else {
                reply(out, id, Map.of());
            }
        }
    }

    private static void modern(PrintStream out, Object id, String method, Map<String, Object> params, Map<?, ?> meta,
                               boolean dual, boolean tasks) throws Exception {
        List<String> versions = dual ? List.of("2025-11-25", MODERN) : List.of(MODERN);
        Object version = meta.get("io.modelcontextprotocol/protocolVersion");
        if (!MODERN.equals(version)) {
            error(out, id, -32022, "Unsupported protocol version", Map.of("supported", versions,
                    "requested", String.valueOf(version)));
            return;
        }
        if (!(meta.get("io.modelcontextprotocol/clientCapabilities") instanceof Map<?, ?> capabilities)) {
            error(out, id, -32602, "_meta needs clientCapabilities", null);
            return;
        }
        Map<?, ?> declared = capabilities.get("extensions") instanceof Map<?, ?> e ? e : Map.of();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("resultType", "complete");
        switch (method) {
            case "server/discover" -> {
                result.put("supportedVersions", versions);
                Map<String, Object> offered = new LinkedHashMap<>();
                offered.put("tools", Map.of());
                offered.put("resources", Map.of());
                if (tasks) {
                    offered.put("extensions", Map.of(TASKS, Map.of()));
                }
                result.put("capabilities", offered);
                result.put("serverInfo", Map.of("name", "stdio-modern", "version", "1"));
            }
            case "tools/list" -> {
                result.put("tools", List.of(Map.of("name", "echo", "inputSchema", Map.of("type", "object")),
                        Map.of("name", "ask", "inputSchema", Map.of("type", "object"))));
                result.put("ttlMs", 60_000);
                result.put("cacheScope", "private");
            }
            case "resources/read" -> result.put("contents", List.of(Map.of("uri", params.get("uri"), "text", "hi")));
            case "tools/call" -> {
                String name = String.valueOf(params.get("name"));
                Map<?, ?> arguments = params.get("arguments") instanceof Map<?, ?> a ? a : Map.of();
                switch (name) {
                    case "ask" -> {
                        if (params.get("inputResponses") instanceof Map<?, ?> answers
                                && "stdio-state-1".equals(params.get("requestState"))) {
                            result.put("content", List.of(Map.of("type", "text",
                                    "text", "thanks " + ((Map<?, ?>) answers.get("login")).get("content"))));
                        } else {
                            result.put("resultType", "input_required");
                            result.put("inputRequests", Map.of("login", Map.of("method", "elicitation/create",
                                    "params", Map.of("mode", "form", "message", "Your login?",
                                            "requestedSchema", Map.of("type", "object")))));
                            result.put("requestState", "stdio-state-1");
                        }
                    }
                    case "slow" -> {
                        if (declared.containsKey(TASKS)) {
                            result.put("resultType", "task");
                            result.put("taskId", "stdio-task-1");
                            result.put("status", "working");
                            result.put("createdAt", "2026-10-07T00:00:00Z");
                            result.put("lastUpdatedAt", "2026-10-07T00:00:00Z");
                            result.put("ttlMs", 60_000);
                        } else {
                            result.put("content", List.of(Map.of("type", "text", "text", "done at once")));
                        }
                    }
                    case "progress" -> {
                        Object token = meta.get("progressToken");
                        if (token != null) {
                            for (int i = 1; i <= 3; i++) {
                                out.println(JSON.writeValueAsString(Map.of("jsonrpc", "2.0",
                                        "method", "notifications/progress", "params", Map.of("progressToken", token,
                                                "progress", i, "total", 3, "message", "step " + i))));
                            }
                        }
                        result.put("content", List.of(Map.of("type", "text", "text", "progressed")));
                    }
                    case "big" -> result.put("content", List.of(Map.of("type", "text",
                            "text", "x".repeat(((Number) arguments.get("size")).intValue()))));
                    case "exit" -> {
                        System.exit(3);
                        return;
                    }
                    default -> result.put("content", List.of(Map.of("type", "text", "text", "modern " + name)));
                }
                result.put("_meta", Map.of("io.modelcontextprotocol/serverInfo",
                        Map.of("name", "stdio-modern", "version", "1")));
            }
            case "tasks/get" -> {
                if (!declared.containsKey(TASKS)) {
                    error(out, id, -32021, "Missing required client capability", null);
                    return;
                }
                result.put("taskId", params.get("taskId"));
                result.put("status", "completed");
                result.put("createdAt", "2026-10-07T00:00:00Z");
                result.put("lastUpdatedAt", "2026-10-07T00:00:00Z");
                result.put("ttlMs", 60_000);
                result.put("result", Map.of("content", List.of(Map.of("type", "text", "text", "finished"))));
            }
            default -> {
                error(out, id, -32601, "Method not found", null);
                return;
            }
        }
        reply(out, id, result);
    }

    private static void reply(PrintStream out, Object id, Object result) throws Exception {
        out.println(JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", id, "result", result)));
    }

    private static void error(PrintStream out, Object id, int code, String message, Object data) throws Exception {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        if (data != null) {
            error.put("data", data);
        }
        out.println(JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", id, "error", error)));
    }

    private static synchronized void append(Path log, String line) throws Exception {
        Files.writeString(log, line + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
    }
}
