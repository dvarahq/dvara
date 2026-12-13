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

import com.dvarahq.gateway.core.mcp.McpProgressListener;
import com.dvarahq.gateway.core.net.ResponseTooLargeException;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The gateway as an MCP {@code 2026-07-28} client of a STDIO server.
 *
 * <p>The revision has no handshake and no session on STDIO either: "All request metadata for the stdio transport is
 * carried inline in the JSON-RPC message body", and "an open connection, such as a STDIO process, is not a
 * conversation or session". So one process serves every caller of the server on this pod, as the handshake path's
 * pooled process does. Each request is one line with a new id and the client's {@code _meta}; the answer is the line
 * whose id matches. A {@code notifications/progress} goes to the call that sent its token; any other
 * notification, and any request the server writes (it "MUST NOT"), is dropped.
 *
 * <p>The process is read through {@link BoundedStdioClientTransport}: a message over the byte limit is refused
 * as it is read, the process is stopped, and every waiting call fails at once with the refusal, which the connector
 * answers with {@code MCP_RESPONSE_TOO_LARGE}. A process that exits fails its waiting calls at once as well. A call
 * that gets no answer in time is cancelled with {@code notifications/cancelled}: on STDIO "there is no per-request
 * stream to close".
 */
final class StatelessStdioClient implements StatelessMcpChannel, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(StatelessStdioClient.class);

    /** The process could not be reached: it did not start, it exited, or it was stopped. */
    static final class ServerGone extends IOException {
        ServerGone(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** The server did not answer in time. Its cause is a {@link TimeoutException}, read as "did not answer in time". */
    static final class NoAnswer extends IOException {
        NoAnswer(Duration timeout) {
            super("the STDIO MCP server did not answer in " + timeout.toMillis() + " ms",
                    new TimeoutException("no answer"));
        }
    }

    private final BoundedStdioClientTransport transport;
    private final McpJsonMapper json;
    private final Duration timeout;
    private final Map<String, Object> clientInfo;
    private final String command;

    private final ConcurrentHashMap<Long, CompletableFuture<StatelessMcpClient.Answer>> waiting =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, McpProgressListener> progress = new ConcurrentHashMap<>();

    /** Why the process can no longer be used, or {@code null} while it can. */
    private volatile IOException ended;

    /**
     * Starts the server's process.
     *
     * @param params          the server's command, arguments and environment
     * @param json            reads and writes the messages
     * @param maxMessageBytes the most bytes one message from the server may have
     * @param timeout         how long a request waits for its answer
     * @param clientInfo      the gateway as the client it says it is
     * @throws ServerGone when the process could not be started
     */
    StatelessStdioClient(ServerParameters params, McpJsonMapper json, int maxMessageBytes, Duration timeout,
                         Map<String, Object> clientInfo) throws ServerGone {
        this.json = json;
        this.timeout = timeout;
        this.clientInfo = clientInfo;
        this.command = params.getCommand();
        this.transport = new BoundedStdioClientTransport(params, json, maxMessageBytes, this::refused);
        transport.onEnd(() -> end(new ServerGone("the STDIO MCP server exited", null)));
        try {
            transport.connect(message -> message.doOnNext(this::received).then(Mono.empty())).block();
        } catch (RuntimeException e) {
            ended = new ServerGone("the STDIO MCP server could not start", e);
            throw (ServerGone) ended;
        }
    }

    /** Whether the process can still take requests. */
    boolean alive() {
        return ended == null;
    }

    @Override
    public StatelessMcpClient.Answer send(String version, String method, Map<String, Object> params,
                                          Map<String, Object> clientCapabilities, String credential,
                                          Map<String, String> extraHeaders, StatelessMcpClient.Progress asked)
            throws IOException {
        return send(version, method, params, clientCapabilities, asked, timeout);
    }

    /**
     * Sends one request and waits at most {@code within} for its answer. The credential and headers of the HTTP
     * binding have no place here: "There is no header layer", and a STDIO server takes its credentials from its
     * environment.
     */
    StatelessMcpClient.Answer send(String version, String method, Map<String, Object> params,
                                   Map<String, Object> clientCapabilities, StatelessMcpClient.Progress asked,
                                   Duration within) throws IOException {
        IOException gone = ended;
        if (gone != null) {
            throw new ServerGone(gone.getMessage(), gone);
        }
        long id = StatelessMcpClient.IDS.incrementAndGet();
        CompletableFuture<StatelessMcpClient.Answer> answer = new CompletableFuture<>();
        waiting.put(id, answer);
        if (asked != null) {
            progress.put(asked.token(), asked.listener());
        }
        try {
            Map<String, Object> withMeta = StatelessMcpClient.withMeta(params, version, clientInfo,
                    clientCapabilities, asked);
            transport.sendMessage(new McpSchema.JSONRPCRequest(McpSchema.JSONRPC_VERSION, method, id, withMeta))
                    .block(within);
            gone = ended;
            if (gone != null && !answer.isDone()) {
                // The process ended between the check above and the write; nothing will answer.
                answer.completeExceptionally(gone);
            }
            return answer.get(within.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            cancel(id);
            throw new NoAnswer(within);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancel(id);
            throw new IOException("interrupted", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ResponseTooLargeException tooLarge) {
                throw new IOException("the STDIO MCP server's answer was too large", tooLarge);
            }
            if (cause instanceof IOException io) {
                throw new ServerGone(io.getMessage(), io);
            }
            throw new IOException(cause);
        } catch (RuntimeException e) {
            // The write failed: the process is gone.
            throw new ServerGone("could not write to the STDIO MCP server", e);
        } finally {
            waiting.remove(id);
            if (asked != null) {
                progress.remove(asked.token());
            }
        }
    }

    /** "To cancel an in-flight request, the client MUST send a notifications/cancelled notification". */
    private void cancel(long id) {
        if (ended != null) {
            return;
        }
        try {
            transport.sendMessage(new McpSchema.JSONRPCNotification(McpSchema.JSONRPC_VERSION,
                    "notifications/cancelled",
                    Map.of("requestId", id, "reason", "the gateway stopped waiting for the answer")))
                    .block(Duration.ofSeconds(1));
        } catch (RuntimeException e) {
            log.debug("Could not cancel a request to STDIO MCP server {}: {}", command, e.toString());
        }
    }

    /** One message from the server. */
    @SuppressWarnings("unchecked")
    private void received(McpSchema.JSONRPCMessage message) {
        if (message instanceof McpSchema.JSONRPCResponse response) {
            Long id = idOf(response.id());
            CompletableFuture<StatelessMcpClient.Answer> answer = id != null ? waiting.get(id) : null;
            if (answer == null) {
                log.debug("STDIO MCP server {} answered a request no call is waiting for", command);
                return;
            }
            if (response.error() != null) {
                answer.complete(new StatelessMcpClient.Answer(200, null, response.error()));
            } else {
                Map<String, Object> result = response.result() instanceof Map<?, ?> r
                        ? new LinkedHashMap<>((Map<String, Object>) r) : new LinkedHashMap<>();
                answer.complete(new StatelessMcpClient.Answer(200, result, null));
            }
        } else if (message instanceof McpSchema.JSONRPCNotification notification
                && McpSchema.METHOD_NOTIFICATION_PROGRESS.equals(notification.method())
                && notification.params() instanceof Map<?, ?> params) {
            progress(params);
        } else if (message instanceof McpSchema.JSONRPCRequest) {
            // "The server MUST NOT write JSON-RPC requests to stdout": input it needs comes in an MRTR result.
            log.debug("STDIO MCP server {} sent a request on 2026-07-28; it was dropped", command);
        }
    }

    /**
     * A {@code notifications/progress} to the call that sent its token. One for a token no running call sent
     * is dropped: "Progress notifications MUST only reference tokens that ... Were provided in an active request".
     */
    private void progress(Map<?, ?> params) {
        McpProgressListener listener = params.get("progressToken") instanceof String token
                ? progress.get(token) : null;
        if (listener == null || !(params.get("progress") instanceof Number value)) {
            return;
        }
        try {
            listener.onProgress(value.doubleValue(),
                    params.get("total") instanceof Number total ? total.doubleValue() : null,
                    params.get("message") instanceof String text ? text : null);
        } catch (RuntimeException e) {
            log.debug("Could not pass on an MCP progress notification: {}", e.toString());
        }
    }

    /** The id the client sent, as a number, whatever form the server echoed it in; {@code null} for another. */
    private static Long idOf(Object id) {
        if (id instanceof Number n) {
            return n.longValue();
        }
        try {
            return id != null ? Long.valueOf(String.valueOf(id)) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** A message passed the byte limit: the transport stops the process; every waiting call fails with the refusal. */
    private void refused(ResponseTooLargeException refusal) {
        end(refusal);
    }

    private void end(Exception why) {
        if (ended == null) {
            ended = why instanceof IOException io ? io : new ServerGone("the STDIO MCP server was stopped", why);
        }
        waiting.values().forEach(answer -> answer.completeExceptionally(why));
    }

    /** Stops the process and fails any call still waiting. */
    @Override
    public void close() {
        end(new ServerGone("the STDIO MCP server was stopped", null));
        try {
            transport.closeGracefully().block();
        } catch (RuntimeException e) {
            log.debug("Error stopping STDIO MCP server {}: {}", command, e.toString());
        }
    }
}
