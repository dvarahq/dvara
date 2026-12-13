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

import com.dvarahq.gateway.core.net.ResponseLimits;
import com.dvarahq.gateway.core.net.ResponseTooLargeException;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.InetAddress;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.function.Consumer;

/**
 * The HTTP client the MCP SDK reaches a native MCP server through, with its answers held to the plane's response
 * limits.
 *
 * <p>The SDK reads each answer with its own body subscriber: a JSON answer is gathered whole, an SSE answer line by
 * line. Both hold a whole message before parsing it. This client counts the bytes as they arrive, before the SDK's
 * subscriber sees them, and stops the read at the first chunk past a limit:</p>
 * <ul>
 *   <li>A JSON answer, and each event of an SSE answer, is held to {@code maxBodyBytes}. A stated
 *       {@code Content-Length} over it is refused before any byte is read.</li>
 *   <li>All the events of the SSE answer to one call (a {@code POST}) are held to {@code maxStreamBytes}. The
 *       session's standing stream (a {@code GET}) lives as long as the session, so it is held per event only.</li>
 * </ul>
 * <p>A refusal is delivered to the SDK's subscriber as a {@link ResponseTooLargeException}, and reported to
 * {@code onRefusal}. The SDK does not always pass the failure on to the waiting call: not when the refused bytes
 * were on the session's standing stream, or after an earlier event of the same answer, and not reliably once part of
 * a JSON answer has reached it. Left there, the call would wait out the SDK's request timeout. So the connector ends
 * the session on the report, which fails the waiting call at once, and tells it why.</p>
 *
 * <p>On the legacy SSE transport it also tells {@code onStreamEnd} when the session's standing stream fails: answered
 * with a status other than 2xx, refused over a limit, failed, or ended. The SDK only logs that, so
 * {@link FailFastSseClientTransport} fails the waiting call with it at once.</p>
 */
final class ResponseLimitedHttpClient extends HttpClient {

    private final HttpClient delegate;
    private final ResponseLimits limits;
    private final Consumer<ResponseTooLargeException> onRefusal;
    /** Told when the standing stream (a {@code GET}) fails or ends; {@code null} when no one listens. */
    private final Consumer<Throwable> onStreamEnd;

    ResponseLimitedHttpClient(HttpClient delegate, ResponseLimits limits, Consumer<ResponseTooLargeException> onRefusal,
                              Consumer<Throwable> onStreamEnd) {
        this.delegate = delegate;
        this.limits = limits;
        this.onRefusal = onRefusal;
        this.onStreamEnd = onStreamEnd;
    }

    /** A builder whose client is this one around the client the given builder makes. */
    static HttpClient.Builder builder(HttpClient.Builder delegate, ResponseLimits limits,
                                      Consumer<ResponseTooLargeException> onRefusal) {
        return builder(delegate, limits, onRefusal, null);
    }

    /** The same, also telling {@code onStreamEnd} when the standing stream fails or ends. */
    static HttpClient.Builder builder(HttpClient.Builder delegate, ResponseLimits limits,
                                      Consumer<ResponseTooLargeException> onRefusal, Consumer<Throwable> onStreamEnd) {
        return new Builder(delegate, limits, onRefusal, onStreamEnd);
    }

    @Override
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        return delegate.send(request, limited(request, handler));
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
        return delegate.sendAsync(request, limited(request, handler));
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler,
                                                            HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
        return delegate.sendAsync(request, limited(request, handler), pushPromiseHandler);
    }

    private <T> HttpResponse.BodyHandler<T> limited(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
        boolean call = "POST".equalsIgnoreCase(request.method());
        Consumer<Throwable> standing = onStreamEnd != null && "GET".equalsIgnoreCase(request.method())
                ? onStreamEnd : null;
        return info -> {
            if (standing != null && (info.statusCode() < 200 || info.statusCode() >= 300)) {
                // Told before the SDK reads the body: its own failure, if any, says nothing of the status.
                tell(standing, new StatelessMcpClient.HttpStatusException(info.statusCode()));
            }
            String type = info.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
            boolean sse = type.contains("text/event-stream");
            long stated = info.headers().firstValueAsLong("Content-Length").orElse(-1L);
            long whole = sse ? (call ? limits.maxStreamBytes() : 0) : limits.maxBodyBytes();
            long perEvent = sse ? limits.maxBodyBytes() : 0;
            ResponseTooLargeException refusedUpFront = whole > 0 && stated > whole
                    ? new ResponseTooLargeException(whole, sse) : null;
            return new Counting<>(handler.apply(info), whole, perEvent, sse, refusedUpFront, onRefusal, standing);
        };
    }

    private static void tell(Consumer<Throwable> listener, Throwable cause) {
        try {
            listener.accept(cause);
        } catch (RuntimeException ignored) {
            // the answer is read the same whether or not the listener copes
        }
    }

    /** Counts the bytes of one answer on their way to the SDK's subscriber. */
    static final class Counting<T> implements HttpResponse.BodySubscriber<T> {

        private final HttpResponse.BodySubscriber<T> inner;
        private final long whole;
        private final long perEvent;
        private final boolean sse;
        private final Consumer<ResponseTooLargeException> onRefusal;
        /** Told when this standing stream fails or ends; {@code null} for any other answer. */
        private final Consumer<Throwable> onEnd;
        private ResponseTooLargeException refused;
        private Flow.Subscription subscription;
        private long total;
        private long inEvent;
        private boolean lineEnded;

        Counting(HttpResponse.BodySubscriber<T> inner, long whole, long perEvent, boolean sse,
                 ResponseTooLargeException refusedUpFront, Consumer<ResponseTooLargeException> onRefusal,
                 Consumer<Throwable> onEnd) {
            this.inner = inner;
            this.onEnd = onEnd;
            this.whole = whole;
            this.perEvent = perEvent;
            this.sse = sse;
            this.refused = refusedUpFront;
            this.onRefusal = onRefusal;
        }

        @Override
        public CompletionStage<T> getBody() {
            return inner.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            inner.onSubscribe(subscription);
            if (refused != null) {
                subscription.cancel();
                report();
                inner.onError(refused);
            }
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (refused != null) {
                return;
            }
            for (ByteBuffer item : items) {
                count(item);
                if (refused != null) {
                    subscription.cancel();
                    report();
                    inner.onError(refused);
                    return;
                }
            }
            inner.onNext(items);
        }

        /** Counts one chunk without moving its position; for SSE, the event count restarts at each blank line. */
        private void count(ByteBuffer item) {
            int length = item.remaining();
            total += length;
            if (whole > 0 && total > whole) {
                refused = new ResponseTooLargeException(whole, sse);
                return;
            }
            if (perEvent <= 0) {
                return;
            }
            for (int i = item.position(); i < item.limit(); i++) {
                byte b = item.get(i);
                if (b == '\n') {
                    if (lineEnded) {
                        inEvent = 0;   // a blank line ends the event
                    }
                    lineEnded = true;
                } else if (b != '\r') {
                    lineEnded = false;
                    if (++inEvent > perEvent) {
                        refused = new ResponseTooLargeException(perEvent, false);
                        return;
                    }
                }
            }
        }

        /** Reports every refusal: the SDK does not always pass the failure on to the waiting call. */
        private void report() {
            if (onRefusal != null) {
                try {
                    onRefusal.accept(refused);
                } catch (RuntimeException ignored) {
                    // the refusal stands whether or not the listener copes
                }
            }
            ended(refused);
        }

        @Override
        public void onError(Throwable throwable) {
            if (refused == null) {
                inner.onError(throwable);
                ended(throwable);
            }
        }

        @Override
        public void onComplete() {
            if (refused == null) {
                inner.onComplete();
                ended(new FailFastSseClientTransport.StreamClosed());
            }
        }

        /** Tells the listener of a standing stream that it failed or ended. */
        private void ended(Throwable cause) {
            if (onEnd != null) {
                tell(onEnd, cause);
            }
        }
    }

    // --- the rest is the delegate's ------------------------------------------------------------------------------

    @Override
    public Optional<CookieHandler> cookieHandler() {
        return delegate.cookieHandler();
    }

    @Override
    public Optional<Duration> connectTimeout() {
        return delegate.connectTimeout();
    }

    @Override
    public Redirect followRedirects() {
        return delegate.followRedirects();
    }

    @Override
    public Optional<ProxySelector> proxy() {
        return delegate.proxy();
    }

    @Override
    public SSLContext sslContext() {
        return delegate.sslContext();
    }

    @Override
    public SSLParameters sslParameters() {
        return delegate.sslParameters();
    }

    @Override
    public Optional<Authenticator> authenticator() {
        return delegate.authenticator();
    }

    @Override
    public Version version() {
        return delegate.version();
    }

    @Override
    public Optional<Executor> executor() {
        return delegate.executor();
    }

    @Override
    public void shutdown() {
        delegate.shutdown();
    }

    @Override
    public boolean awaitTermination(Duration duration) throws InterruptedException {
        return delegate.awaitTermination(duration);
    }

    @Override
    public boolean isTerminated() {
        return delegate.isTerminated();
    }

    @Override
    public void shutdownNow() {
        delegate.shutdownNow();
    }

    @Override
    public void close() {
        delegate.close();
    }

    private static final class Builder implements HttpClient.Builder {

        private final HttpClient.Builder delegate;
        private final ResponseLimits limits;
        private final Consumer<ResponseTooLargeException> onRefusal;
        private final Consumer<Throwable> onStreamEnd;

        Builder(HttpClient.Builder delegate, ResponseLimits limits, Consumer<ResponseTooLargeException> onRefusal,
                Consumer<Throwable> onStreamEnd) {
            this.delegate = delegate;
            this.limits = limits;
            this.onRefusal = onRefusal;
            this.onStreamEnd = onStreamEnd;
        }

        @Override
        public HttpClient.Builder cookieHandler(CookieHandler cookieHandler) {
            delegate.cookieHandler(cookieHandler);
            return this;
        }

        @Override
        public HttpClient.Builder connectTimeout(Duration duration) {
            delegate.connectTimeout(duration);
            return this;
        }

        @Override
        public HttpClient.Builder sslContext(SSLContext sslContext) {
            delegate.sslContext(sslContext);
            return this;
        }

        @Override
        public HttpClient.Builder sslParameters(SSLParameters sslParameters) {
            delegate.sslParameters(sslParameters);
            return this;
        }

        @Override
        public HttpClient.Builder executor(Executor executor) {
            delegate.executor(executor);
            return this;
        }

        @Override
        public HttpClient.Builder followRedirects(Redirect policy) {
            delegate.followRedirects(policy);
            return this;
        }

        @Override
        public HttpClient.Builder version(Version version) {
            delegate.version(version);
            return this;
        }

        @Override
        public HttpClient.Builder priority(int priority) {
            delegate.priority(priority);
            return this;
        }

        @Override
        public HttpClient.Builder proxy(ProxySelector proxySelector) {
            delegate.proxy(proxySelector);
            return this;
        }

        @Override
        public HttpClient.Builder authenticator(Authenticator authenticator) {
            delegate.authenticator(authenticator);
            return this;
        }

        @Override
        public HttpClient.Builder localAddress(InetAddress localAddr) {
            delegate.localAddress(localAddr);
            return this;
        }

        @Override
        public HttpClient build() {
            return new ResponseLimitedHttpClient(delegate.build(), limits, onRefusal, onStreamEnd);
        }
    }
}
