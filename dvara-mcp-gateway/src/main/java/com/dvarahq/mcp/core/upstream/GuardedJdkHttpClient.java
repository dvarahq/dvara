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

import com.dvarahq.gateway.core.net.EgressGuardedHttp;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.InetAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The JDK {@link HttpClient} shape the MCP SDK takes, sending through {@link EgressGuardedHttp}.
 *
 * <p>The SDK's HTTP transports take only a JDK client, and the JDK client resolves the server's host itself, with no
 * hook to check the answer. So a registered server whose name passed the URL check when it was saved could resolve to
 * loopback or a cloud metadata address for the call itself. This client sends each request with the guarded client
 * instead, which checks the address it connects to, and hands the answer to the SDK's body subscriber as it arrives,
 * so SSE streams flow as before. Redirects are never followed, as before.</p>
 *
 * <p>Only what the SDK uses is implemented: {@code send}, {@code sendAsync} and HTTP/1.1. The request's timeout, when
 * it has one, bounds the wait for the answer's headers, as in the JDK client.</p>
 */
final class GuardedJdkHttpClient extends HttpClient {

    private static final ScheduledExecutorService TIMEOUTS = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "mcp-upstream-timeouts");
        t.setDaemon(true);
        return t;
    });

    private static final Executor SENDERS = Executors.newVirtualThreadPerTaskExecutor();

    private final EgressGuardedHttp http;
    private final Duration connectTimeout;

    /** Signs each request with SigV4 just before it is sent, for a server behind AWS IAM; null signs none. */
    private final com.dvarahq.gateway.core.aws.UpstreamSigV4Signer signer;

    private GuardedJdkHttpClient(EgressGuardedHttp http, Duration connectTimeout,
                                 com.dvarahq.gateway.core.aws.UpstreamSigV4Signer signer) {
        this.http = http;
        this.connectTimeout = connectTimeout;
        this.signer = signer;
    }

    /**
     * Guarded clients, one per connect timeout, shared by every session of one connector: the SDK builds a client per
     * session and never closes it, so a pool per session would only grow.
     */
    static final class Clients {

        private final RegisteredUpstreamEgress egress;
        private final Map<List<Object>, EgressGuardedHttp> byTimeout = new ConcurrentHashMap<>();

        /** The key the last checked handshake found for each pin, while it is not the pinned one. */
        private final Map<String, String> mismatches = new ConcurrentHashMap<>();

        /** The key a server pinned to {@code tlsKeyPin} last presented instead, or null when the last one matched. */
        String lastMismatch(String tlsKeyPin) {
            return tlsKeyPin == null ? null : mismatches.get(tlsKeyPin);
        }

        /** The trust a pinned connection starts from; null is the JVM's trust store. A test sets its own CA. */
        private volatile javax.net.ssl.X509TrustManager baseTrust;

        Clients(RegisteredUpstreamEgress egress) {
            this.egress = egress;
        }

        /** A builder for the SDK; what it sets other than the connect timeout is not used. */
        HttpClient.Builder builder() {
            return builder(null);
        }

        /**
         * The same, for a server whose TLS key is pinned: each HTTPS connection is refused in its handshake
         * unless the server's key is {@code tlsKeyPin}, after the usual certificate and host-name checks. Null pins
         * nothing.
         */
        HttpClient.Builder builder(String tlsKeyPin) {
            return builder(tlsKeyPin, null);
        }

        /**
         * The same, signing every request with {@code signer} (SigV4) once its headers and body are final. Null
         * signs nothing.
         */
        HttpClient.Builder builder(String tlsKeyPin, com.dvarahq.gateway.core.aws.UpstreamSigV4Signer signer) {
            return new Builder(this, tlsKeyPin, signer);
        }

        void baseTrustForTests(javax.net.ssl.X509TrustManager trust) {
            this.baseTrust = trust;
            byTimeout.clear();
        }

        private EgressGuardedHttp forTimeout(Duration connectTimeout, String tlsKeyPin) {
            Duration timeout = connectTimeout != null ? connectTimeout : Duration.ZERO;
            return byTimeout.computeIfAbsent(Arrays.asList(timeout, tlsKeyPin), k -> {
                EgressGuardedHttp.Builder builder = egress.http()
                        .connectTimeout(connectTimeout)
                        .readTimeout(null);   // an SSE stream can be quiet for as long as the session lasts
                if (tlsKeyPin != null) {
                    builder.tls(pinned(tlsKeyPin));
                }
                return builder.build();
            });
        }

        private SSLContext pinned(String tlsKeyPin) {
            try {
                SSLContext context = SSLContext.getInstance("TLS");
                context.init(null, new javax.net.ssl.TrustManager[] {
                        new TlsKeyPinTrustManager(baseTrust != null ? baseTrust : jvmTrust(), tlsKeyPin, found -> {
                            if (found == null) {
                                mismatches.remove(tlsKeyPin);
                            } else {
                                mismatches.put(tlsKeyPin, found);
                            }
                        })}, null);
                return context;
            } catch (java.security.GeneralSecurityException e) {
                throw new IllegalStateException("Could not set up the TLS key pin check", e);
            }
        }

        private static javax.net.ssl.X509TrustManager jvmTrust() throws java.security.GeneralSecurityException {
            javax.net.ssl.TrustManagerFactory factory = javax.net.ssl.TrustManagerFactory.getInstance(
                    javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
            factory.init((java.security.KeyStore) null);
            for (javax.net.ssl.TrustManager manager : factory.getTrustManagers()) {
                if (manager instanceof javax.net.ssl.X509TrustManager x509) {
                    return x509;
                }
            }
            throw new java.security.KeyStoreException("no X509 trust manager");
        }
    }

    @Override
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        var response = sendAsync(request, handler);
        try {
            return response.get();
        } catch (InterruptedException interrupted) {
            if (!response.cancel(true)) {
                // Headers may have won the race. No caller will consume this streaming response.
                response.thenAccept(answer -> {
                    if (answer.body() instanceof AutoCloseable stream) {
                        try {
                            stream.close();
                        } catch (Exception ignored) {
                            // Preserve the original interruption.
                        }
                    }
                });
            }
            throw interrupted;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IOException(cause);
        }
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
        CompletableFuture<HttpResponse<T>> result = new CompletableFuture<>();
        SENDERS.execute(() -> {
            try {
                exchange(request, handler, result);
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        return result;
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler,
                                                            HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
        return sendAsync(request, handler);   // HTTP/1.1: no server push
    }

    /** One request: send it, then feed its body to the handler's subscriber, completing {@code result} as the JDK does. */
    private <T> void exchange(HttpRequest request, HttpResponse.BodyHandler<T> handler,
                              CompletableFuture<HttpResponse<T>> result) throws IOException {
        HttpUriRequestBase outbound = new HttpUriRequestBase(request.method(), request.uri());
        // Cancelling the JDK future alone leaves the Apache request waiting for headers.
        result.whenComplete((ignored, failure) -> {
            if (result.isCancelled()) {
                outbound.cancel();
            }
        });
        if (result.isCancelled()) {
            return;
        }
        request.headers().map().forEach((name, values) -> values.forEach(v -> outbound.addHeader(name, v)));
        byte[] body = body(request);
        if (body != null) {
            String type = request.headers().firstValue("Content-Type").orElse(null);
            outbound.setEntity(new ByteArrayEntity(body, type != null ? ContentType.parseLenient(type) : null));
        }
        if (signer != null) {
            // Signed last, over the headers and the body exactly as they go out. Any Authorization the transport
            // set is replaced: a SigV4 server never receives a bearer credential.
            outbound.removeHeaders("Authorization");
            List<Map.Entry<String, String>> sent = new ArrayList<>();
            for (Header header : outbound.getHeaders()) {
                sent.add(Map.entry(header.getName(), header.getValue()));
            }
            signer.sign(request.method(), request.uri(), sent, body).forEach(outbound::setHeader);
        }

        if (result.isCancelled()) {
            return;
        }
        AtomicBoolean timedOut = new AtomicBoolean();
        ScheduledFuture<?> timer = request.timeout()
                .map(t -> TIMEOUTS.schedule(() -> {
                    timedOut.set(true);
                    outbound.cancel();
                }, t.toMillis(), TimeUnit.MILLISECONDS))
                .orElse(null);
        EgressGuardedHttp.Streamed answer;
        try {
            answer = http.open(outbound);
        } catch (IOException e) {
            if (timedOut.get()) {
                throw new HttpTimeoutException("request timed out");
            }
            throw e;
        } finally {
            if (timer != null) {
                timer.cancel(false);
            }
        }
        if (timedOut.get()) {
            answer.close();
            throw new HttpTimeoutException("request timed out");
        }

        HttpHeaders headers = headers(answer.headers());
        int status = answer.status();
        if (signer != null) {
            signer.observe(request.uri(), status, answer.header("Date"));   // clock skew, per host
        }
        HttpResponse.BodySubscriber<T> subscriber = handler.apply(new Info(status, headers));
        Feed feed = new Feed(answer, subscriber);
        result.whenComplete((ignored, failure) -> {
            if (result.isCancelled()) {
                feed.cancel();
            }
        });
        subscriber.getBody().whenComplete((value, failure) -> {
            if (failure != null) {
                result.completeExceptionally(failure instanceof CompletionException c && c.getCause() != null
                        ? c.getCause() : failure);
            } else {
                result.complete(new Answer<>(request, status, headers, value));
            }
        });
        feed.run();
    }

    /** The request body, gathered whole: the SDK sends JSON messages, never a stream. Null when there is none. */
    private static byte[] body(HttpRequest request) throws IOException {
        Optional<HttpRequest.BodyPublisher> publisher = request.bodyPublisher();
        if (publisher.isEmpty() || publisher.get().contentLength() == 0) {
            return null;
        }
        CompletableFuture<byte[]> gathered = new CompletableFuture<>();
        publisher.get().subscribe(new Flow.Subscriber<>() {
            private final ByteArrayOutputStream out = new ByteArrayOutputStream();

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                byte[] bytes = new byte[item.remaining()];
                item.get(bytes);
                out.writeBytes(bytes);
            }

            @Override
            public void onError(Throwable throwable) {
                gathered.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                gathered.complete(out.toByteArray());
            }
        });
        try {
            return gathered.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while reading the request body");
        } catch (ExecutionException e) {
            throw new IOException("the request body could not be read", e.getCause());
        }
    }

    private static HttpHeaders headers(Header[] received) {
        Map<String, List<String>> map = new LinkedHashMap<>();
        for (Header header : received) {
            map.computeIfAbsent(header.getName(), k -> new ArrayList<>()).add(header.getValue());
        }
        return HttpHeaders.of(map, (name, value) -> true);
    }

    /**
     * Hands the body to the subscriber as it arrives, as much as it asks for. A cancel from the subscriber (the SDK
     * closing a session, or a response limit) ends the connection without reading the rest.
     */
    private static final class Feed implements Flow.Subscription {

        private final EgressGuardedHttp.Streamed answer;
        private final HttpResponse.BodySubscriber<?> subscriber;
        private final Object lock = new Object();
        private long demand;
        private volatile boolean cancelled;

        Feed(EgressGuardedHttp.Streamed answer, HttpResponse.BodySubscriber<?> subscriber) {
            this.answer = answer;
            this.subscriber = subscriber;
        }

        @Override
        public void request(long n) {
            synchronized (lock) {
                demand = demand + n < 0 ? Long.MAX_VALUE : demand + n;
                lock.notifyAll();
            }
        }

        @Override
        public void cancel() {
            cancelled = true;
            synchronized (lock) {
                lock.notifyAll();
            }
            answer.close();
        }

        void run() {
            subscriber.onSubscribe(this);
            byte[] buffer = new byte[8192];
            try (InputStream in = answer.body()) {
                while (true) {
                    synchronized (lock) {
                        while (demand == 0 && !cancelled) {
                            lock.wait();
                        }
                        if (cancelled) {
                            return;
                        }
                        demand--;
                    }
                    int read = in.read(buffer);
                    if (read < 0) {
                        break;
                    }
                    subscriber.onNext(List.of(ByteBuffer.wrap(Arrays.copyOf(buffer, read))));
                }
                if (!cancelled) {
                    subscriber.onComplete();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                answer.close();
                if (!cancelled) {
                    subscriber.onError(e);
                }
            } catch (IOException | RuntimeException e) {
                if (!cancelled) {
                    subscriber.onError(e);
                }
            }
        }
    }

    private record Info(int statusCode, HttpHeaders headers) implements HttpResponse.ResponseInfo {
        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }
    }

    private record Answer<T>(HttpRequest request, int statusCode, HttpHeaders headers, T body)
            implements HttpResponse<T> {
        @Override
        public Optional<HttpResponse<T>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return request.uri();
        }

        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }
    }

    // ------------------------------------------------------------------ the JDK client's settings

    @Override
    public Optional<CookieHandler> cookieHandler() {
        return Optional.empty();
    }

    @Override
    public Optional<Duration> connectTimeout() {
        return Optional.ofNullable(connectTimeout);
    }

    @Override
    public Redirect followRedirects() {
        return Redirect.NEVER;
    }

    @Override
    public Optional<ProxySelector> proxy() {
        return Optional.empty();
    }

    @Override
    public SSLContext sslContext() {
        try {
            return SSLContext.getDefault();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public SSLParameters sslParameters() {
        return sslContext().getDefaultSSLParameters();
    }

    @Override
    public Optional<Authenticator> authenticator() {
        return Optional.empty();
    }

    @Override
    public Version version() {
        return Version.HTTP_1_1;
    }

    @Override
    public Optional<Executor> executor() {
        return Optional.empty();
    }

    /** Takes the SDK's connect timeout; the other settings are the guarded client's own. */
    private static final class Builder implements HttpClient.Builder {

        private final Clients clients;
        private final String tlsKeyPin;
        private final com.dvarahq.gateway.core.aws.UpstreamSigV4Signer signer;
        private Duration connectTimeout;

        Builder(Clients clients, String tlsKeyPin, com.dvarahq.gateway.core.aws.UpstreamSigV4Signer signer) {
            this.clients = clients;
            this.tlsKeyPin = tlsKeyPin;
            this.signer = signer;
        }

        @Override
        public HttpClient.Builder connectTimeout(Duration duration) {
            this.connectTimeout = duration;
            return this;
        }

        @Override
        public HttpClient.Builder cookieHandler(CookieHandler cookieHandler) {
            return this;
        }

        @Override
        public HttpClient.Builder sslContext(SSLContext sslContext) {
            return this;
        }

        @Override
        public HttpClient.Builder sslParameters(SSLParameters sslParameters) {
            return this;
        }

        @Override
        public HttpClient.Builder executor(Executor executor) {
            return this;
        }

        @Override
        public HttpClient.Builder followRedirects(Redirect policy) {
            return this;
        }

        @Override
        public HttpClient.Builder version(Version version) {
            return this;
        }

        @Override
        public HttpClient.Builder priority(int priority) {
            return this;
        }

        @Override
        public HttpClient.Builder proxy(ProxySelector proxySelector) {
            return this;
        }

        @Override
        public HttpClient.Builder authenticator(Authenticator authenticator) {
            return this;
        }

        @Override
        public HttpClient.Builder localAddress(InetAddress localAddr) {
            return this;
        }

        @Override
        public HttpClient build() {
            return new GuardedJdkHttpClient(clients.forTimeout(connectTimeout, tlsKeyPin), connectTimeout, signer);
        }
    }
}
