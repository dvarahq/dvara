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

import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The SDK's legacy SSE transport (2024-11-05), made to fail a call at once when its event stream fails.
 *
 * <p>On that transport every answer comes back on one event stream (a {@code GET}), and nothing is sent until the
 * server names its message endpoint on that stream. SDK 2.0.1 only logs a failure of the stream: a refused address,
 * a refused connection, a status such as 401, a stream that ends, or an event over the size limit.
 * A call then waits for an endpoint or an answer that cannot come, until the SDK's own timeout, and is reported as a
 * timeout. Streamable HTTP has no such stream to wait on, so there the same failures are reported at once.</p>
 *
 * <p>This class wraps the SDK's transport and passes everything to it. It is told when the stream fails: by the
 * transport's own {@code connect}, and by the HTTP client the transport reads through, which sees the stream's status
 * and its end ({@link ResponseLimitedHttpClient}). From then on a message waiting to be sent, a request waiting for
 * its answer, and every later message fail at once with that failure, so the caller gets the reason the same way as on
 * Streamable HTTP. The session is then closed by the connector as for any failed call, which lets go of the stream.</p>
 */
final class FailFastSseClientTransport implements McpClientTransport {

    /** The stream ended with no error: the server closed it. */
    static final class StreamClosed extends IOException {
        StreamClosed() {
            super("the MCP server closed its event stream", null);
        }
    }

    private final McpClientTransport delegate;
    /** How long a request is watched for its answer: as long as the SDK waits for it. */
    private final Duration requestTimeout;
    /** Errors once the stream has failed; a late subscriber gets the same error. */
    private final Sinks.Empty<Void> failed = Sinks.empty();
    /** The requests sent and not yet answered, by id. */
    private final Map<String, Sinks.Empty<Void>> waiting = new ConcurrentHashMap<>();
    private volatile Throwable failure;

    /**
     * @param build          builds the SDK's transport, given the listener its HTTP client tells when the event
     *                       stream fails
     * @param requestTimeout how long the SDK waits for an answer
     */
    FailFastSseClientTransport(Function<Consumer<Throwable>, McpClientTransport> build, Duration requestTimeout) {
        this.requestTimeout = requestTimeout;
        this.delegate = build.apply(this::streamFailed);
    }

    /** The event stream failed: everything waiting on it, and everything sent later, fails with this. */
    synchronized void streamFailed(Throwable cause) {
        if (failure != null) {
            return;
        }
        failure = cause;
        failed.tryEmitError(cause);
        waiting.values().forEach(answer -> answer.tryEmitError(cause));
        waiting.clear();
    }

    @Override
    public Mono<Void> connect(Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler) {
        return delegate.connect(in -> handler.apply(in.doOnNext(this::received)))
                .doOnError(this::streamFailed);
    }

    /** An answer arrived on the stream: its request is no longer waiting. */
    private void received(McpSchema.JSONRPCMessage message) {
        if (message instanceof McpSchema.JSONRPCResponse response && response.id() != null) {
            Sinks.Empty<Void> answer = waiting.remove(String.valueOf(response.id()));
            if (answer != null) {
                answer.tryEmitEmpty();
            }
        }
    }

    /**
     * Sends through the SDK's transport, which first waits for the message endpoint; a failed stream ends that wait.
     * The SDK fails a request whose send fails, and ignores the send's completion. So a request's send completes only
     * when its answer arrives, and fails if the stream fails first: the request then fails at once, with the reason.
     */
    @Override
    public Mono<Void> sendMessage(McpSchema.JSONRPCMessage message) {
        return Mono.defer(() -> {
            String id = message instanceof McpSchema.JSONRPCRequest request && request.id() != null
                    ? String.valueOf(request.id()) : null;
            Sinks.Empty<Void> answer = id != null ? Sinks.empty() : null;
            synchronized (this) {
                if (failure != null) {
                    return Mono.error(failure);
                }
                if (id != null) {
                    waiting.put(id, answer);
                }
            }
            Mono<Void> sent = delegate.sendMessage(message).or(failed.asMono());
            if (id == null) {
                return sent;
            }
            return sent.then(answer.asMono().take(requestTimeout))
                    .doFinally(signal -> waiting.remove(id, answer));
        });
    }

    /** The requests sent and not yet answered, failed or given up on; for tests. */
    int waitingCount() {
        return waiting.size();
    }

    @Override
    public Mono<Void> closeGracefully() {
        return delegate.closeGracefully().doFinally(signal -> {
            waiting.values().forEach(Sinks.Empty::tryEmitEmpty);
            waiting.clear();
        });
    }

    @Override
    public void setExceptionHandler(Consumer<Throwable> handler) {
        delegate.setExceptionHandler(handler);
    }

    @Override
    public <T> T unmarshalFrom(Object data, TypeRef<T> typeRef) {
        return delegate.unmarshalFrom(data, typeRef);
    }

    @Override
    public List<String> protocolVersions() {
        return delegate.protocolVersions();
    }
}
