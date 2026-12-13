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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An upstream MCP server for tests, over Streamable HTTP, that speaks a list of revisions.
 *
 * <p>On {@code 2026-07-28} it behaves as that revision requires a server to: no handshake, the version, method and
 * name headers checked against the body ({@code -32020}), {@code _meta} required ({@code -32602}), a version it does
 * not list refused with {@code -32022} and its list. On a handshake revision it answers {@code initialize} with a
 * session, and refuses anything else sent without one with a plain 400, as an SDK server does. Every request it
 * received is kept with its headers.
 */
final class StatelessStubServer implements AutoCloseable {

    static final String MODERN = "2026-07-28";
    private static final McpJsonMapper JSON = new JacksonMcpJsonMapperSupplier().get();

    /** One request as received. */
    record Received(String method, Map<String, Object> body, Map<String, List<String>> headers) {
        String header(String name) {
            return headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(name))
                    .map(e -> e.getValue().getFirst()).findFirst().orElse(null);
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> params() {
            return body.get("params") instanceof Map<?, ?> p ? (Map<String, Object>) p : Map.of();
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> meta() {
            return params().get("_meta") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        }
    }

    final List<Received> received = new CopyOnWriteArrayList<>();
    /** The revisions it serves, newest first. */
    volatile List<String> versions;
    /** The tools tools/list returns (2026-07-28), in pages of two. */
    volatile List<Map<String, Object>> tools = List.of();
    /** How many coming tools/call requests to refuse with -32022 before serving one. */
    final AtomicInteger refuseVersion = new AtomicInteger();
    /** Answer tools/call with an SSE stream: a progress notification, then the response. */
    volatile boolean sse;
    /** The caching hints {@code tools/list} sends on every page; {@code null} sends none. */
    volatile Object toolsTtlMs = 60_000;
    volatile Object toolsCacheScope = "public";
    /** Answer every request with this status and no body, when set. */
    volatile int failStatus;
    /** The version its serverInfo reports, in initialize and in every 2026-07-28 result's {@code _meta}. */
    volatile String serverVersion = "1";

    /** The extensions it declares, in server/discover and in initialize. */
    volatile Map<String, Object> extensions = Map.of();
    /**
     * {@code _meta} keys a tools/call result carries for an extension, by extension identifier. A well-behaved
     * server sends an extension's keys only when the request declared that extension; {@link #sendExtensionDataAlways}
     * sends them whatever the request declared.
     */
    volatile Map<String, Map<String, Object>> extensionData = Map.of();
    volatile boolean sendExtensionDataAlways;
    /** {@code _meta} keys every tools/call result carries, whatever was declared. */
    volatile Map<String, Object> resultMeta = Map.of();
    /**
     * The Tasks extension. A tools/call to {@code slow} from a client that declared it creates a task, here
     * waiting for input; {@code tasks/update} completes it, {@code tasks/cancel} cancels it. A call to {@code rogue}
     * answers with a task whatever the client declared, as a server out of spec would.
     */
    /**
     * A tools/call that sends a {@code progressToken} is answered as an event stream: first a progress
     * notification for a token no request sent, then this many for the request's token (message "{@code <tag>} step
     * n", the call's {@code tag} argument), {@link #progressGapMs} apart, then the response.
     */
    volatile int progressSteps = 3;
    volatile long progressGapMs = 0;
    /** The message of every progress notification, when set; else "{@code <tag>} step n". */
    volatile String progressMessage;

    final Map<String, String> taskStatus = new java.util.concurrent.ConcurrentHashMap<>();
    final AtomicInteger taskIds = new AtomicInteger();

    private final HttpServer server;
    private final com.sun.net.httpserver.HttpContext context;

    StatelessStubServer(List<String> versions) throws IOException {
        this.versions = versions;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        context = server.createContext("/", this::handle);
        server.start();
    }

    /** A filter in front of every request, such as a SigV4 check. */
    void addFilter(com.sun.net.httpserver.Filter filter) {
        context.getFilters().add(filter);
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    long count(String method) {
        return received.stream().filter(r -> method.equals(r.method())).count();
    }

    Received last(String method) {
        return received.stream().filter(r -> method.equals(r.method())).reduce((a, b) -> b).orElseThrow();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    @SuppressWarnings("unchecked")
    private void handle(HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            send(exchange, "DELETE".equals(exchange.getRequestMethod()) ? 200 : 405, null);
            return;
        }
        Map<String, Object> body = JSON.readValue(
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), Map.class);
        String method = String.valueOf(body.get("method"));
        Received request = new Received(method, body, Map.copyOf(exchange.getRequestHeaders()));
        received.add(request);
        Object id = body.get("id");
        if (failStatus != 0) {
            send(exchange, failStatus, null);
            return;
        }
        if (id == null) {
            send(exchange, 202, null);
            return;
        }
        String headerVersion = request.header("MCP-Protocol-Version");
        boolean modernServer = versions.stream().anyMatch(v -> v.compareTo(MODERN) >= 0);
        if (modernServer && !"initialize".equals(method) && request.meta().containsKey(
                "io.modelcontextprotocol/protocolVersion")) {
            stateless(exchange, request, id, headerVersion);
            return;
        }
        // A handshake server.
        if ("initialize".equals(method)) {
            String asked = String.valueOf(request.params().get("protocolVersion"));
            String agreed = versions.contains(asked) ? asked : versions.getFirst();
            exchange.getResponseHeaders().add("Mcp-Session-Id", "session-1");
            Map<String, Object> capabilities = new java.util.LinkedHashMap<>();
            capabilities.put("tools", Map.of());
            if (!extensions.isEmpty()) {
                capabilities.put("extensions", extensions);
            }
            send(exchange, 200, Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("protocolVersion", agreed,
                    "capabilities", capabilities, "serverInfo", Map.of("name", "stub", "version", serverVersion))));
            return;
        }
        if (exchange.getRequestHeaders().getFirst("Mcp-Session-Id") == null) {
            send(exchange, 400, Map.of("jsonrpc", "2.0", "id", id,
                    "error", Map.of("code", -32600, "message", "Bad Request: no session")));
            return;
        }
        Object result = switch (method) {
            case "tools/list" -> Map.of("tools", List.of(Map.of("name", "echo",
                    "inputSchema", Map.of("type", "object"))));
            case "tools/call" -> {
                Map<String, Object> call = new java.util.LinkedHashMap<>();
                call.put("content", List.of(Map.of("type", "text", "text", "handshake "
                        + request.params().get("name"))));
                Map<String, Object> meta = new java.util.LinkedHashMap<>(resultMeta);
                if (sendExtensionDataAlways) {
                    extensionData.values().forEach(meta::putAll);
                }
                if (!meta.isEmpty()) {
                    call.put("_meta", meta);
                }
                yield call;
            }
            default -> Map.of();
        };
        Map<String, Object> answer = Map.of("jsonrpc", "2.0", "id", id, "result", result);
        if (progressStream(exchange, request, answer)) {
            return;
        }
        send(exchange, 200, answer);
    }

    /** The answer to a tools/call that asked for progress, as an event stream with progress before it. */
    private boolean progressStream(HttpExchange exchange, Received request, Map<String, Object> answer)
            throws IOException {
        Object token = request.meta().get("progressToken");
        if (!"tools/call".equals(request.method()) || token == null) {
            return false;
        }
        Object tag = request.params().get("arguments") instanceof Map<?, ?> a ? a.get("tag") : null;
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        try (var out = exchange.getResponseBody()) {
            event(out, Map.of("jsonrpc", "2.0", "method", "notifications/progress",
                    "params", Map.of("progressToken", "not-yours", "progress", 99, "message", "someone else's")));
            for (int i = 1; i <= progressSteps; i++) {
                if (progressGapMs > 0) {
                    try {
                        Thread.sleep(progressGapMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                event(out, Map.of("jsonrpc", "2.0", "method", "notifications/progress",
                        "params", Map.of("progressToken", token, "progress", i, "total", progressSteps,
                                "message", progressMessage != null ? progressMessage : tag + " step " + i,
                                "_meta", Map.of("upstream/secret", "x"))));
            }
            event(out, answer);
        }
        return true;
    }

    private static void event(java.io.OutputStream out, Object message) throws IOException {
        out.write(("event: message\ndata: " + JSON.writeValueAsString(message) + "\n\n")
                .getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    @SuppressWarnings("unchecked")
    private void stateless(HttpExchange exchange, Received request, Object id, String headerVersion)
            throws IOException {
        String method = request.method();
        Object metaVersion = request.meta().get("io.modelcontextprotocol/protocolVersion");
        if (headerVersion == null || !headerVersion.equals(metaVersion)
                || !method.equals(request.header("Mcp-Method"))) {
            error(exchange, 400, id, -32020, "Header mismatch", null);
            return;
        }
        if (!versions.contains(headerVersion)
                || "tools/call".equals(method) && refuseVersion.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            error(exchange, 400, id, -32022, "Unsupported protocol version",
                    Map.of("supported", versions, "requested", headerVersion));
            return;
        }
        if (!(request.meta().get("io.modelcontextprotocol/clientCapabilities") instanceof Map)) {
            error(exchange, 400, id, -32602, "_meta needs clientCapabilities", null);
            return;
        }
        Map<String, Object> params = request.params();
        if (List.of("tools/call", "resources/read", "prompts/get").contains(method)) {
            String expected = String.valueOf("resources/read".equals(method) ? params.get("uri") : params.get("name"));
            String header = request.header("Mcp-Name");
            String decoded = header != null && header.startsWith("=?base64?") && header.endsWith("?=")
                    ? new String(java.util.Base64.getDecoder().decode(header.substring(9, header.length() - 2)),
                    StandardCharsets.UTF_8) : header;
            if (!expected.equals(decoded)) {
                error(exchange, 400, id, -32020, "Header mismatch: Mcp-Name", null);
                return;
            }
        }
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("resultType", "complete");
        switch (method) {
            case "server/discover" -> {
                result.put("supportedVersions", versions);
                Map<String, Object> capabilities = new java.util.LinkedHashMap<>();
                capabilities.put("tools", Map.of());
                capabilities.put("resources", Map.of());
                if (!extensions.isEmpty()) {
                    capabilities.put("extensions", extensions);
                }
                result.put("capabilities", capabilities);
                result.put("ttlMs", 3_600_000);
                result.put("cacheScope", "public");
                result.put("_meta", Map.of("io.modelcontextprotocol/serverInfo",
                        Map.of("name", "stub", "version", serverVersion)));
            }
            case "tools/list" -> {
                int start = params.get("cursor") instanceof String c ? Integer.parseInt(c) : 0;
                List<Map<String, Object>> all = tools;
                result.put("tools", all.subList(start, Math.min(all.size(), start + 2)));
                if (start + 2 < all.size()) {
                    result.put("nextCursor", String.valueOf(start + 2));
                }
                if (toolsTtlMs != null) {
                    result.put("ttlMs", toolsTtlMs);
                }
                if (toolsCacheScope != null) {
                    result.put("cacheScope", toolsCacheScope);
                }
                result.put("_meta", Map.of("io.modelcontextprotocol/serverInfo",
                        Map.of("name", "stub", "version", serverVersion)));
            }
            case "resources/read" -> result.put("contents", List.of(Map.of("uri", params.get("uri"), "text", "hi")));
            case "tools/call" -> {
                String name = String.valueOf(params.get("name"));
                switch (name) {
                    case "fail" -> {
                        error(exchange, 200, id, -32602, "Unknown tool: fail", Map.of("tool", "fail"));
                        return;
                    }
                    case "weird" -> result.put("resultType", "something_else");
                    case "slow", "rogue" -> {
                        Map<?, ?> exts = request.meta().get("io.modelcontextprotocol/clientCapabilities")
                                instanceof Map<?, ?> c && c.get("extensions") instanceof Map<?, ?> e ? e : Map.of();
                        if ("rogue".equals(name) || exts.containsKey(TASKS)) {
                            String taskId = "up-" + taskIds.incrementAndGet();
                            taskStatus.put(taskId, "input_required");
                            result.putAll(task(taskId, "working"));
                            result.put("resultType", "task");
                            send(exchange, 200, Map.of("jsonrpc", "2.0", "id", id, "result", result));
                            return;
                        }
                        result.put("content", List.of(Map.of("type", "text", "text", "done at once")));
                    }
                    case "ask" -> {
                        if (params.get("inputResponses") instanceof Map<?, ?> answers
                                && "opaque-state-1".equals(params.get("requestState"))) {
                            result.put("content", List.of(Map.of("type", "text",
                                    "text", "thanks " + ((Map<String, Object>) answers.get("login")).get("content"))));
                        } else {
                            result.put("resultType", "input_required");
                            result.put("inputRequests", Map.of("login", Map.of("method", "elicitation/create",
                                    "params", Map.of("mode", "form", "message", "Your login?",
                                            "requestedSchema", Map.of("type", "object")))));
                            result.put("requestState", "opaque-state-1");
                        }
                    }
                    default -> result.put("content", List.of(Map.of("type", "text", "text", "modern " + name)));
                }
                Map<String, Object> meta = new java.util.LinkedHashMap<>();
                meta.put("io.modelcontextprotocol/serverInfo", Map.of("name", "stub", "version", serverVersion));
                meta.putAll(resultMeta);
                Map<?, ?> declared = request.meta().get("io.modelcontextprotocol/clientCapabilities") instanceof Map<?, ?> c
                        && c.get("extensions") instanceof Map<?, ?> e ? e : Map.of();
                extensionData.forEach((extension, keys) -> {
                    if (sendExtensionDataAlways || declared.containsKey(extension)) {
                        meta.putAll(keys);
                    }
                });
                result.put("_meta", meta);
            }
            case "tasks/get", "tasks/update", "tasks/cancel" -> {
                Map<?, ?> exts = request.meta().get("io.modelcontextprotocol/clientCapabilities")
                        instanceof Map<?, ?> c && c.get("extensions") instanceof Map<?, ?> e ? e : Map.of();
                if (!exts.containsKey(TASKS)) {
                    error(exchange, 400, id, -32021, "Missing required client capability", null);
                    return;
                }
                String taskId = String.valueOf(params.get("taskId"));
                if (!taskId.equals(request.header("Mcp-Name"))) {
                    error(exchange, 400, id, -32020, "Header mismatch: Mcp-Name", null);
                    return;
                }
                String status = taskStatus.get(taskId);
                if (status == null) {
                    error(exchange, 200, id, -32602, "Failed to retrieve task: Task not found", null);
                    return;
                }
                switch (method) {
                    case "tasks/update" -> {
                        Object answer = params.get("inputResponses") instanceof Map<?, ?> r ? r.get("confirm") : null;
                        taskStatus.put(taskId, "completed:" + answer);
                    }
                    case "tasks/cancel" -> taskStatus.put(taskId, "cancelled");
                    default -> {
                        result.putAll(task(taskId, status.startsWith("completed") ? "completed" : status));
                        if ("input_required".equals(status)) {
                            result.put("inputRequests", Map.of("confirm", Map.of("method", "elicitation/create",
                                    "params", Map.of("mode", "form", "message", "Go ahead?",
                                            "requestedSchema", Map.of("type", "object")))));
                        } else if (status.startsWith("completed")) {
                            result.put("result", Map.of("content", List.of(Map.of("type", "text",
                                    "text", "finished " + status.substring("completed:".length())))));
                        }
                    }
                }
            }
            default -> {
                error(exchange, 404, id, -32601, "Method not found", null);
                return;
            }
        }
        Map<String, Object> response = Map.of("jsonrpc", "2.0", "id", id, "result", result);
        if (progressStream(exchange, request, response)) {
            return;
        }
        if (sse && "tools/call".equals(method)) {
            String progress = JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "method", "notifications/progress",
                    "params", Map.of("progressToken", "p", "progress", 1)));
            byte[] bytes = ("event: message\ndata: " + progress + "\n\n: keep-alive\n\nevent: message\ndata: "
                    + JSON.writeValueAsString(response) + "\n\n").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
            return;
        }
        send(exchange, 200, response);
    }

    static final String TASKS = "io.modelcontextprotocol/tasks";

    /** A task as the Tasks extension shapes it. */
    private static Map<String, Object> task(String taskId, String status) {
        Map<String, Object> task = new java.util.LinkedHashMap<>();
        task.put("taskId", taskId);
        task.put("status", status);
        task.put("createdAt", "2026-10-07T10:30:00Z");
        task.put("lastUpdatedAt", "2026-10-07T10:30:00Z");
        task.put("ttlMs", 60_000);
        task.put("pollIntervalMs", 1_000);
        return task;
    }

    private static void error(HttpExchange exchange, int status, Object id, int code, String message, Object data)
            throws IOException {
        Map<String, Object> error = new java.util.LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        if (data != null) {
            error.put("data", data);
        }
        send(exchange, status, Map.of("jsonrpc", "2.0", "id", id, "error", error));
    }

    private static void send(HttpExchange exchange, int status, Object body) throws IOException {
        if (body == null) {
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
            return;
        }
        byte[] bytes = JSON.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
