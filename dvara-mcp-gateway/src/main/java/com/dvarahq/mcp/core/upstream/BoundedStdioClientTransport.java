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

import com.dvarahq.gateway.core.net.ResponseTooLargeException;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The client side of a STDIO MCP server, with each message held to a byte limit.
 *
 * <p>It does what the SDK's {@code StdioClientTransport} does: it starts the server's command, writes one JSON-RPC
 * message per line to its standard input and reads one per line from its standard output. It differs in one place.
 * SDK 2.0.1 stops reading at its limit but does not fail the call that waits for the answer, so the call failed only
 * at the 30-second request timeout, and the server process ran until then. Here a line that passes the limit is
 * refused as soon as the limit is crossed: the read stops, nothing past the limit is held, the server process is
 * stopped, and {@code onRefusal} is told. The connector then ends the session, so the waiting call fails at once with
 * {@code MCP_RESPONSE_TOO_LARGE}, as it does when an HTTP server's answer is too large.</p>
 *
 * <p>The limit counts bytes, as the HTTP limit does. The SDK counted characters.</p>
 *
 * <p>The server starts from an empty environment. It gets the SDK's allow-list from this process and its own
 * {@code env} entries, and nothing else, so it cannot read a provider key or a password this process holds. The
 * gateway's tool calls start STDIO servers here. The control plane cannot build this transport at all
 * ({@link StdioHost}).</p>
 */
final class BoundedStdioClientTransport implements McpClientTransport {

    private static final Logger log = LoggerFactory.getLogger(BoundedStdioClientTransport.class);

    /** How long a server has to exit after TERM before it is killed. */
    static final Duration EXIT_GRACE = Duration.ofSeconds(2);

    /** The longest standard-error line that is logged; the rest of a longer line is dropped. */
    private static final int MAX_STDERR_LINE = 1000;

    /** The most bytes read at once, so the most read past the limit before a message is refused. */
    static final int CHUNK = 8192;

    private final ServerParameters params;
    private final McpJsonMapper json;
    private final int maxMessageBytes;
    private final Consumer<ResponseTooLargeException> onRefusal;
    private final String name;

    private final Sinks.Many<JSONRPCMessage> inbound = Sinks.many().unicast().onBackpressureBuffer();
    private final Object writeLock = new Object();

    private volatile Process process;
    private volatile boolean closing;

    /** The process once it has started. The client may send before {@link #connect} has run, so a send waits on it. */
    private final CompletableFuture<Process> started = new CompletableFuture<>();

    /**
     * @param params          the server's command, arguments and environment
     * @param json            reads and writes the messages
     * @param maxMessageBytes the most bytes one message from the server may have
     * @param onRefusal       told when a message passes the limit; may be null
     */
    BoundedStdioClientTransport(ServerParameters params, McpJsonMapper json, int maxMessageBytes,
                                Consumer<ResponseTooLargeException> onRefusal) {
        if (maxMessageBytes <= 0) {
            throw new IllegalArgumentException("maxMessageBytes must be positive");
        }
        // The last line of defence. Every STDIO start in DVARA builds this transport, so on the control plane none can
        // be built, whichever caller asks.
        StdioHost.check(null);
        this.params = params;
        this.json = json;
        this.maxMessageBytes = maxMessageBytes;
        this.onRefusal = onRefusal;
        this.name = "mcp-stdio-" + params.getCommand().replaceAll(".*[/\\\\]", "");
    }

    @Override
    public Mono<Void> connect(Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>> handler) {
        return Mono.<Void>fromRunnable(() -> {
            inbound.asFlux().flatMap(message -> Mono.just(message).transform(handler)).subscribe();
            List<String> command = new ArrayList<>();
            command.add(params.getCommand());
            command.addAll(params.getArgs());
            ProcessBuilder builder = new ProcessBuilder(command);
            // The child must not see the parent's secrets. ProcessBuilder starts from a copy of the whole
            // parent environment, so empty it. params.getEnv() is already what the child may have: the SDK's
            // allow-list taken from the parent (HOME, LOGNAME, PATH, SHELL, TERM, USER, or the Windows set) with
            // the server's own env entries on top, so those win.
            Map<String, String> environment = builder.environment();
            environment.clear();
            environment.putAll(params.getEnv());
            Process p;
            try {
                p = builder.start();
            } catch (IOException e) {
                RuntimeException failure =
                        new RuntimeException("Failed to start process with command: " + command, e);
                started.completeExceptionally(failure);
                throw failure;
            }
            process = p;
            daemon(name + "-out", () -> readMessages(p));
            daemon(name + "-err", () -> readErrors(p));
            started.complete(p);
            if (closing) {
                shutDown();
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<Void> sendMessage(JSONRPCMessage message) {
        return Mono.fromFuture(started, true).publishOn(Schedulers.boundedElastic()).flatMap(p -> {
            if (closing) {
                return Mono.error(new IllegalStateException("The STDIO MCP server is not running"));
            }
            try {
                // One message per line: a newline inside the JSON would end it early.
                String line = json.writeValueAsString(message)
                        .replace("\r\n", "\\n").replace("\n", "\\n").replace("\r", "\\n");
                OutputStream out = p.getOutputStream();
                synchronized (writeLock) {
                    out.write(line.getBytes(StandardCharsets.UTF_8));
                    out.write('\n');
                    out.flush();
                }
                return Mono.<Void>empty();
            } catch (IOException e) {
                return Mono.error(new RuntimeException("Could not write to the STDIO MCP server", e));
            }
        });
    }

    @Override
    public Mono<Void> closeGracefully() {
        return Mono.<Void>fromRunnable(this::shutDown).subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public <T> T unmarshalFrom(Object data, TypeRef<T> typeRef) {
        return json.convertValue(data, typeRef);
    }

    /** Told once the server's output has ended: it exited, closed it, or was stopped. */
    private volatile Runnable onEnd;

    /**
     * What to run once the server's output has ended, for a client that must fail its waiting calls then rather than
     * at their timeout. Set before {@link #connect}.
     */
    void onEnd(Runnable whenEnded) {
        this.onEnd = whenEnded;
    }

    /** The messages read, for a test that reads without connecting. */
    reactor.core.publisher.Flux<JSONRPCMessage> messagesForTests() {
        return inbound.asFlux();
    }

    /**
     * Reads the server's messages, one per line. A line over the limit is refused when its first byte past the limit
     * arrives: nothing more is read, and the line is not parsed.
     */
    private void readMessages(Process p) {
        try (InputStream in = p.getInputStream()) {
            readMessages(in);
        } catch (IOException e) {
            if (!closing) {
                log.warn("Reading from STDIO MCP server {} failed: {}", params.getCommand(), e.getMessage());
            }
        } finally {
            inbound.tryEmitComplete();
            Runnable whenEnded = onEnd;
            if (whenEnded != null) {
                whenEnded.run();
            }
        }
    }

    /** The loop of {@link #readMessages(Process)}, on any stream; package-private for tests. */
    void readMessages(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        byte[] chunk = new byte[CHUNK];
        int read;
        while (!closing && (read = in.read(chunk)) != -1) {
            int from = 0;
            for (int i = 0; i < read; i++) {
                if (chunk[i] != '\n') {
                    continue;
                }
                if (tooLong(line.size(), i - from)) {
                    refuse();
                    return;
                }
                line.write(chunk, from, i - from);
                deliver(line);
                line.reset();
                from = i + 1;
            }
            if (tooLong(line.size(), read - from)) {
                refuse();
                return;
            }
            line.write(chunk, from, read - from);
        }
        if (!closing && line.size() > 0) {
            deliver(line);
        }
    }

    /** Whether a line holding {@code held} bytes, plus {@code more}, would pass the limit. */
    private boolean tooLong(int held, int more) {
        return (long) held + more > maxMessageBytes;
    }

    private void deliver(ByteArrayOutputStream line) {
        byte[] bytes = line.toByteArray();
        int length = bytes.length;
        if (length > 0 && bytes[length - 1] == '\r') {
            length--;
        }
        if (length == 0) {
            return;
        }
        String text = new String(bytes, 0, length, StandardCharsets.UTF_8);
        JSONRPCMessage message;
        try {
            message = McpSchema.deserializeJsonRpcMessage(json, text);
        } catch (Exception e) {
            // The server wrote something that is not a message. Its text is not logged: it may hold anything.
            log.warn("STDIO MCP server {} wrote a line that is not a JSON-RPC message ({} bytes); it was skipped",
                    params.getCommand(), length);
            return;
        }
        if (!inbound.tryEmitNext(message).isSuccess() && !closing) {
            log.warn("STDIO MCP server {}: a message could not be passed on", params.getCommand());
        }
    }

    /** The line passed the limit: stop reading, stop the server and say so. */
    private void refuse() {
        if (closing) {
            return;
        }
        closing = true;
        log.warn("STDIO MCP server {} sent a message larger than {} bytes; it was refused and the server stopped",
                params.getCommand(), maxMessageBytes);
        // Told first, so the waiting call fails now, not after the server's exit grace.
        if (onRefusal != null) {
            onRefusal.accept(new ResponseTooLargeException(maxMessageBytes, false));
        }
        shutDown();
    }

    /**
     * Stops the server and every process it started: standard input is closed, TERM is sent, and after
     * {@link #EXIT_GRACE} anything still running is killed. The reader threads end when the pipes close.
     */
    private void shutDown() {
        closing = true;
        inbound.tryEmitComplete();
        started.completeExceptionally(new IllegalStateException("The STDIO MCP server was stopped"));
        Process p = process;
        if (p == null) {
            return;
        }
        List<ProcessHandle> children = p.descendants().toList();
        try {
            p.getOutputStream().close();
        } catch (IOException ignored) {
            // the server already closed it
        }
        children.forEach(ProcessHandle::destroy);
        p.destroy();
        try {
            if (!p.waitFor(EXIT_GRACE.toMillis(), TimeUnit.MILLISECONDS)) {
                log.warn("STDIO MCP server {} did not exit after TERM; killing it", params.getCommand());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        children.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
        if (p.isAlive()) {
            p.destroyForcibly();
        }
        closeQuietly(p.getInputStream());
        closeQuietly(p.getErrorStream());
    }

    /** Logs the server's standard error, a line at a time, each cut to {@link #MAX_STDERR_LINE} characters. */
    private void readErrors(Process p) {
        try (InputStream in = new java.io.BufferedInputStream(p.getErrorStream())) {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') {
                    log.info("STDERR from MCP server {}: {}", params.getCommand(),
                            line.toString(StandardCharsets.UTF_8).stripTrailing());
                    line.reset();
                } else if (line.size() < MAX_STDERR_LINE) {
                    line.write(b);
                }
            }
        } catch (IOException e) {
            // the pipe was closed on shutdown
        }
    }

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException ignored) {
            // already closed
        }
    }

    private static void daemon(String threadName, Runnable task) {
        Thread.ofPlatform().name(threadName).daemon(true).start(task);
    }
}
