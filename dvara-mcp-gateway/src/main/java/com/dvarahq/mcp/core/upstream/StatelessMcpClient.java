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
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse.JSONRPCError;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/**
 * The gateway as an MCP {@code 2026-07-28} client over Streamable HTTP.
 *
 * <p>No Java MCP SDK release speaks this revision (2.0.1 stops at {@code 2025-11-25}), so the connector sends it
 * itself. The revision has no handshake and no session: each request is one POST that carries everything the server
 * needs. What this class sends on each one:
 * <ul>
 *   <li>{@code MCP-Protocol-Version}, which "MUST" match the {@code _meta} version, and {@code Mcp-Method}.
 *       {@code Mcp-Name} on {@code tools/call}, {@code resources/read}, {@code prompts/get} and the task methods,
 * Base64-encoded when
 *       the name is not header-safe. Any {@code Mcp-Param-*} the caller passes.</li>
 *   <li>{@code Accept: application/json, text/event-stream}: the client "MUST support both".</li>
 *   <li>{@code params._meta} with {@code io.modelcontextprotocol/protocolVersion},
 *       {@code io.modelcontextprotocol/clientCapabilities} (required) and {@code io.modelcontextprotocol/clientInfo}
 *       (a SHOULD).</li>
 *   <li>The server's credential where its upstream auth puts it (a bearer token by default), and a new
 *       JSON-RPC id each time, so an MRTR retry is a new
 *       request as the revision requires.</li>
 * </ul>
 * An SSE answer is read up to the response with the request's id. A {@code notifications/progress} before it, for
 * the progress token this request sent, goes to the call's {@link Progress} listener; every other notification
 * is skipped. Nothing is kept between requests.
 *
 * <p>It sends through the HTTP client it is given, which for the connector is the guarded, size-limited client every
 * native MCP call uses. It never follows a redirect.
 */
final class StatelessMcpClient implements StatelessMcpChannel {

    static final String VERSION_HEADER = "MCP-Protocol-Version";
    static final String METHOD_HEADER = "Mcp-Method";
    static final String NAME_HEADER = "Mcp-Name";

    static final String META_VERSION = "io.modelcontextprotocol/protocolVersion";
    static final String META_CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities";
    static final String META_CLIENT_INFO = "io.modelcontextprotocol/clientInfo";
    static final String META_SERVER_INFO = "io.modelcontextprotocol/serverInfo";

    /** {@code HeaderMismatch}, {@code MissingRequiredClientCapability}, {@code UnsupportedProtocolVersion}. */
    static final int HEADER_MISMATCH = -32020;
    static final int MISSING_REQUIRED_CLIENT_CAPABILITY = -32021;
    static final int UNSUPPORTED_PROTOCOL_VERSION = -32022;
    /** The errors only a server on 2026-07-28 or later sends: one of them says the server is modern. */
    static final Set<Integer> MODERN_ERRORS = Set.of(HEADER_MISMATCH, MISSING_REQUIRED_CLIENT_CAPABILITY,
            UNSUPPORTED_PROTOCOL_VERSION);

    /** The methods whose request names its target in {@code Mcp-Name}. */
    static final Set<String> NAMED_METHODS = Set.of(McpSchema.METHOD_TOOLS_CALL, McpSchema.METHOD_RESOURCES_READ,
            McpSchema.METHOD_PROMPT_GET, com.dvarahq.mcp.core.tasks.McpTasks.GET,
            com.dvarahq.mcp.core.tasks.McpTasks.UPDATE, com.dvarahq.mcp.core.tasks.McpTasks.CANCEL);

    private static final Executor EXCHANGES = Executors.newVirtualThreadPerTaskExecutor();
    /** Request ids, shared with {@link StatelessStdioClient}: each request, an MRTR retry among them, gets a new one. */
    static final AtomicLong IDS = new AtomicLong();

    private final HttpClient http;
    private final URI endpoint;
    private final McpJsonMapper json;
    private final Duration timeout;
    private final Map<String, Object> clientInfo;
    /** The auth headers for a credential: the server's placement and the call's extra headers. */
    private final java.util.function.Function<String, Map<String, String>> authHeaders;

    /** A client that sends the credential as a bearer token, and nothing else. */
    StatelessMcpClient(HttpClient http, URI endpoint, McpJsonMapper json, Duration timeout,
                       Map<String, Object> clientInfo) {
        this(http, endpoint, json, timeout, clientInfo, StatelessMcpClient::bearer);
    }

    /** @param authHeaders the headers to send for a credential, by name in order */
    StatelessMcpClient(HttpClient http, URI endpoint, McpJsonMapper json, Duration timeout,
                       Map<String, Object> clientInfo,
                       java.util.function.Function<String, Map<String, String>> authHeaders) {
        this.http = http;
        this.endpoint = endpoint;
        this.json = json;
        this.timeout = timeout;
        this.clientInfo = clientInfo;
        this.authHeaders = authHeaders;
    }

    private static Map<String, String> bearer(String credential) {
        return credential != null && !credential.isBlank() ? Map.of("Authorization", "Bearer " + credential) : Map.of();
    }

    /**
     * One answer: the HTTP status, and the JSON-RPC result or error. Both are {@code null} when the body was not a
     * JSON-RPC response, as a server on an older revision may answer.
     */
    record Answer(int status, Map<String, Object> result, JSONRPCError error) {

        /** A JSON-RPC error that only a 2026-07-28 server sends. */
        boolean modernError() {
            return error != null && MODERN_ERRORS.contains(error.code());
        }
    }

    /** The answer had a status the client cannot read as MCP, with no JSON-RPC body (a 500, a proxy page). */
    static final class HttpStatusException extends IOException {
        private final int status;

        HttpStatusException(int status) {
            super("HTTP " + status);
            this.status = status;
        }

        int status() {
            return status;
        }
    }

    /**
     * The progress asked for on one request: the token sent in its {@code _meta}, the gateway's own, and where
     * the server's notifications for it go.
     */
    record Progress(String token, com.dvarahq.gateway.core.mcp.McpProgressListener listener) {
    }

    /** A 2xx answer whose body was not a JSON-RPC response. */
    static final class UnreadableAnswer extends IOException {
        UnreadableAnswer(String message) {
            super(message);
        }
    }

    /**
     * Sends one request and waits, at most the timeout, for its answer.
     *
     * @param version            the revision the request is on
     * @param method             the JSON-RPC method
     * @param params             the request's params; any {@code _meta} in it is replaced by the client's own
     * @param clientCapabilities the capabilities declared for this request
     * @param credential         sent as a bearer token when not blank
     * @param extraHeaders       {@code Mcp-Param-*} headers, already encoded
     */
    Answer send(String version, String method, Map<String, Object> params, Map<String, Object> clientCapabilities,
                String credential, Map<String, String> extraHeaders) throws IOException {
        return send(version, method, params, clientCapabilities, credential, extraHeaders, null);
    }

    /** As {@link #send(String, String, Map, Map, String, Map)}, asking for progress when {@code progress} is given. */
    @Override
    public Answer send(String version, String method, Map<String, Object> params,
                       Map<String, Object> clientCapabilities, String credential, Map<String, String> extraHeaders,
                       Progress progress) throws IOException {
        long id = IDS.incrementAndGet();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jsonrpc", "2.0");
        body.put("id", id);
        body.put("method", method);
        Map<String, Object> withMeta = withMeta(params, version, clientInfo, clientCapabilities, progress);
        body.put("params", withMeta);

        HttpRequest.Builder request = HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header(VERSION_HEADER, version)
                .header(METHOD_HEADER, method)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if (NAMED_METHODS.contains(method)) {
            // A task method names its task: "the client MUST set the Mcp-Name header to the value of
            // params.taskId", the server's own id here.
            Object name = McpSchema.METHOD_RESOURCES_READ.equals(method) ? withMeta.get("uri")
                    : com.dvarahq.mcp.core.tasks.McpTasks.METHODS.contains(method) ? withMeta.get("taskId")
                    : withMeta.get("name");
            if (name != null) {
                request.header(NAME_HEADER, McpParamHeaders.encode(String.valueOf(name)));
            }
        }
        if (extraHeaders != null) {
            extraHeaders.forEach(request::header);
        }
        // The credential where the server puts it, and the call's extra headers; Bearer by default.
        authHeaders.apply(credential).forEach(request::header);
        McpUpstreamTracing.current().forEach(request::setHeader);
        return exchange(request.build(), id, progress);
    }

    /**
     * A request's params with the client's {@code _meta}: the revision, the client's identity and capabilities, and the
     * progress token when progress is asked for. Any {@code _meta} the params had is replaced. The same on every
     * transport: on STDIO "all request metadata ... is carried inline in the JSON-RPC message body".
     */
    static Map<String, Object> withMeta(Map<String, Object> params, String version, Map<String, Object> clientInfo,
                                        Map<String, Object> clientCapabilities, Progress progress) {
        Map<String, Object> withMeta = new LinkedHashMap<>(params != null ? params : Map.of());
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(META_VERSION, version);
        meta.put(META_CLIENT_INFO, clientInfo);
        meta.put(META_CLIENT_CAPABILITIES, clientCapabilities != null ? clientCapabilities : Map.of());
        if (progress != null) {
            meta.put("progressToken", progress.token());
        }
        // The call's trace context, in the keys this revision reserves for it, on HTTP and STDIO alike.
        McpUpstreamTracing.putMeta(meta);
        withMeta.put("_meta", meta);
        return withMeta;
    }

    private Answer exchange(HttpRequest request, long id, Progress progress) throws IOException {
        AtomicReference<Stream<String>> open = new AtomicReference<>();
        // FutureTask interrupts the thread waiting on HTTP. Cancelling supplyAsync would only discard its result.
        FutureTask<Answer> answer = new FutureTask<>(() -> {
            try {
                HttpResponse<Stream<String>> response = http.send(request, HttpResponse.BodyHandlers.ofLines());
                open.set(response.body());
                try (Stream<String> lines = response.body()) {
                    return read(response.statusCode(), contentType(response), lines.iterator(), id, progress);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new UncheckedIOException(new IOException("interrupted", e));
            }
        });
        EXCHANGES.execute(answer);
        try {
            return answer.get(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new HttpTimeoutException("the MCP server did not answer in " + timeout.toMillis() + " ms");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof UncheckedIOException u) {
                throw u.getCause();
            }
            if (cause instanceof RuntimeException r) {
                throw r;
            }
            throw new IOException(cause);
        } finally {
            if (answer.cancel(true)) {
                Stream<String> stream = open.get();
                if (stream != null) {
                    stream.close();
                }
            }
        }
    }

    private static String contentType(HttpResponse<?> response) {
        return response.headers().firstValue("Content-Type").orElse("").toLowerCase(java.util.Locale.ROOT);
    }

    /** The answer in the body: a JSON object, or the event of an SSE stream that answers the request. */
    Answer read(int status, String contentType, Iterator<String> lines, long id) throws IOException {
        return read(status, contentType, lines, id, null);
    }

    /** As {@link #read(int, String, Iterator, long)}, passing on the progress for {@code progress}'s token. */
    Answer read(int status, String contentType, Iterator<String> lines, long id, Progress progress)
            throws IOException {
        if (contentType.startsWith("text/event-stream")) {
            StringBuilder data = new StringBuilder();
            while (true) {
                String line = lines.hasNext() ? lines.next() : null;
                if (line == null || line.isEmpty()) {
                    if (!data.isEmpty()) {
                        Answer found = response(status, data.toString(), id);
                        if (found != null) {
                            return found;
                        }
                        if (progress != null) {
                            progress(data.toString(), progress);
                        }
                        data.setLength(0);
                    }
                    if (line == null) {
                        throw new UnreadableAnswer("the event stream ended before the answer");
                    }
                } else if (line.startsWith("data:")) {
                    if (!data.isEmpty()) {
                        data.append('\n');
                    }
                    data.append(line.substring(line.startsWith("data: ") ? 6 : 5));
                }
            }
        }
        StringBuilder whole = new StringBuilder();
        lines.forEachRemaining(l -> whole.append(l).append('\n'));
        Answer found = whole.toString().isBlank() ? null : response(status, whole.toString(), id);
        if (found != null) {
            return found;
        }
        if (status >= 200 && status < 300) {
            throw new UnreadableAnswer("the answer was not a JSON-RPC response");
        }
        return new Answer(status, null, null);
    }

    /**
     * A {@code notifications/progress} for this request's token, passed to its listener. Anything else, a
     * notification for another token among them, is dropped: "Progress notifications MUST only reference tokens that
     * ... Were provided in an active request".
     */
    private void progress(String message, Progress progress) {
        try {
            Map<?, ?> parsed = json.readValue(message, Map.class);
            if (parsed == null || !McpSchema.METHOD_NOTIFICATION_PROGRESS.equals(parsed.get("method"))
                    || !(parsed.get("params") instanceof Map<?, ?> params)
                    || !progress.token().equals(params.get("progressToken"))
                    || !(params.get("progress") instanceof Number value)) {
                return;
            }
            progress.listener().onProgress(value.doubleValue(),
                    params.get("total") instanceof Number total ? total.doubleValue() : null,
                    params.get("message") instanceof String text ? text : null);
        } catch (IOException | RuntimeException e) {
            // A notification the gateway cannot read, or a listener that failed, never fails the call.
        }
    }

    /** The JSON-RPC response in a message, or {@code null} when it is something else (a notification, not JSON). */
    @SuppressWarnings("unchecked")
    private Answer response(int status, String message, long id) {
        Map<String, Object> parsed;
        try {
            parsed = json.readValue(message, Map.class);
        } catch (IOException | RuntimeException e) {
            return null;
        }
        if (parsed == null || !(parsed.containsKey("result") || parsed.containsKey("error"))) {
            return null;
        }
        Object answeredId = parsed.get("id");
        boolean ours = answeredId == null || Objects.equals(String.valueOf(answeredId), String.valueOf(id))
                || answeredId instanceof Number n && n.longValue() == id;
        if (!ours) {
            return null;
        }
        if (parsed.get("error") instanceof Map<?, ?> error) {
            int code = error.get("code") instanceof Number n ? n.intValue() : McpSchema.ErrorCodes.INTERNAL_ERROR;
            return new Answer(status, null, new JSONRPCError(code,
                    error.get("message") != null ? String.valueOf(error.get("message")) : "", error.get("data")));
        }
        Map<String, Object> result = parsed.get("result") instanceof Map<?, ?> r
                ? new LinkedHashMap<>((Map<String, Object>) r) : new LinkedHashMap<>();
        return new Answer(status, result, null);
    }
}
