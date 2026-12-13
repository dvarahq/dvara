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
package com.dvarahq.gateway.core.net;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;

import javax.net.ssl.SSLContext;
import java.io.Closeable;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.function.Predicate;

/**
 * An HTTP client for requests to an address a user or caller chose: an A2A peer, a workspace's Ollama, a
 * push-notification webhook, a tenant's identity provider.
 *
 * <p>{@link EgressUrlValidator} checks such a URL by resolving its host. The request resolves the host again, a moment
 * or a month later, and the answer can be different: a name that was public when it was checked can point at
 * 169.254.169.254 or 10.0.0.5 when the request is made (DNS rebinding). This client checks the address it is about to
 * connect to. Its DNS resolver passes every answer through {@link EgressUrlValidator#isBlockedAddress}, and refuses
 * the whole answer, before any connection, when one address is refused.</p>
 *
 * <p>The private-network setting is the caller's. With private networks allowed, RFC 1918, CGNAT and IPv6 ULA answers
 * pass; loopback, the any-address, link-local and cloud metadata, and multicast never do, as in
 * {@link EgressUrlValidator#reject(String, boolean)}.</p>
 *
 * <p>Redirects are never followed, retries and cookies are off. Callers keep their own timeouts and size
 * limits. Built on Apache HttpClient 5 because the JDK client has no per-client DNS hook.</p>
 */
public final class EgressGuardedHttp {

    /** Resolves a host name. The JVM's DNS outside tests; tests supply the answer they need. */
    @FunctionalInterface
    public interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    /**
     * A refused address, raised from inside the client's DNS lookup. It extends {@link UnknownHostException} because
     * that is what the lookup may throw; callers that report "does not resolve" should look for this type first, with
     * {@link #refused(Throwable)}.
     */
    public static final class BlockedAddressException extends UnknownHostException {
        public BlockedAddressException(String host) {
            super(host + " resolves to a private or reserved network address");
        }
    }

    private final CloseableHttpClient client;

    private EgressGuardedHttp(CloseableHttpClient client) {
        this.client = client;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** The guarded client itself, for callers that use Apache HttpClient directly. */
    public CloseableHttpClient client() {
        return client;
    }

    /** A request factory on the guarded client, for a {@code RestClient}. */
    public ClientHttpRequestFactory requestFactory() {
        return new HttpComponentsClientHttpRequestFactory(client);
    }

    /** The status of an answer, and its body as text when it was read. */
    public record Answer(int status, String body) {
    }

    /**
     * POST {@code json} to {@code url} with {@code headers} (Content-Type is set here). For callers written against
     * the JDK client's send-and-read shape: webhook delivery and guardrail plugins.
     *
     * @param readBody read the answer's body as UTF-8 text; otherwise it is discarded and {@link Answer#body} is null
     * @throws IOException a {@link BlockedAddressException} (see {@link #refused}) when the address is refused
     */
    public Answer postJson(URI url, Map<String, String> headers, String json, boolean readBody) throws IOException {
        HttpPost post = new HttpPost(url);
        headers.forEach(post::setHeader);
        post.setEntity(new StringEntity(json, ContentType.APPLICATION_JSON));
        return client.execute(post, response -> {
            String body = null;
            if (response.getEntity() != null) {
                body = readBody ? EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8) : null;
                EntityUtils.consume(response.getEntity());
            }
            return new Answer(response.getCode(), body);
        });
    }

    /**
     * Send {@code request} and return as soon as the answer's headers arrive, with its body still to read: an SSE
     * stream, or a body the caller hands on as it arrives. Closing the answer, or its body, ends the
     * connection without reading the rest, so a stream that never ends cannot hold the caller.
     *
     * @throws IOException a {@link BlockedAddressException} (see {@link #refused}) when the address is refused
     */
    public Streamed open(HttpUriRequestBase request) throws IOException {
        return new Streamed(request, client.executeOpen(null, request, null));
    }

    /** An answer whose body is read as it arrives. See {@link #open}. */
    public static final class Streamed implements Closeable {

        private final HttpUriRequestBase request;
        private final ClassicHttpResponse response;
        private final InputStream body;

        private Streamed(HttpUriRequestBase request, ClassicHttpResponse response) throws IOException {
            this.request = request;
            this.response = response;
            HttpEntity entity = response.getEntity();
            InputStream content = entity != null ? entity.getContent() : InputStream.nullInputStream();
            this.body = new FilterInputStream(content) {
                @Override
                public void close() {
                    Streamed.this.close();
                }
            };
        }

        public int status() {
            return response.getCode();
        }

        /** The value of the first header with this name, or null. */
        public String header(String name) {
            Header header = response.getFirstHeader(name);
            return header != null ? header.getValue() : null;
        }

        /** Every header, in the order received. */
        public Header[] headers() {
            return response.getHeaders();
        }

        /** The length the answer states, or -1. */
        public long contentLength() {
            HttpEntity entity = response.getEntity();
            return entity != null ? entity.getContentLength() : -1;
        }

        public InputStream body() {
            return body;
        }

        /** Ends the connection. The rest of the body is not read. */
        @Override
        public void close() {
            // Cancelling first shuts the connection, so closing the response cannot block reading what is left.
            request.cancel();
            try {
                response.close();
            } catch (IOException | RuntimeException ignored) {
                // the connection is already shut
            }
        }
    }

    /** True when {@code failure}, or one of its causes, is the connect-time refusal. */
    public static boolean refused(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof BlockedAddressException) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    /** The settings of one guarded client. */
    public static final class Builder {

        private boolean allowPrivateNetworks;
        private Resolver resolver = InetAddress::getAllByName;
        private Duration connectTimeout = Duration.ofSeconds(5);
        private Duration readTimeout = Duration.ofSeconds(10);
        private boolean httpsOnly;
        private String httpsOnlyMessage = "Requests must use HTTPS";
        private Predicate<InetAddress> refuse;
        private SSLContext sslContext;
        private String[] tlsVersions;
        private int maxConnections = 50;
        private int maxConnectionsPerHost = 10;

        private Builder() {
        }

        /** Allow RFC 1918, CGNAT and IPv6 ULA answers. The always-blocked group stays blocked. Off by default. */
        public Builder allowPrivateNetworks(boolean allow) {
            this.allowPrivateNetworks = allow;
            return this;
        }

        /** Who answers DNS lookups; every answer is still checked. For tests. */
        public Builder resolver(Resolver resolver) {
            this.resolver = resolver;
            return this;
        }

        /** {@code null} waits as long as the operating system does. */
        public Builder connectTimeout(Duration timeout) {
            this.connectTimeout = timeout;
            return this;
        }

        /** How long to wait for the answer, and between bytes of it. {@code null} waits without limit. */
        public Builder readTimeout(Duration timeout) {
            this.readTimeout = timeout;
            return this;
        }

        /** Refuse a plain-HTTP request in the client itself, before it opens a connection. */
        public Builder httpsOnly(String message) {
            this.httpsOnly = true;
            this.httpsOnlyMessage = message;
            return this;
        }

        /**
         * The TLS of every HTTPS connection: whose certificates are trusted, and which TLS versions are offered
         * (an A2A peer's own trust store and minimum version). Host-name checking stays on. Without this, the
         * JVM's default {@link SSLContext} (which holds {@code dvara.tls.trusted-certificates}) and default
         * versions.
         */
        public Builder tls(SSLContext context, String... versions) {
            this.sslContext = context;
            this.tlsVersions = versions == null || versions.length == 0 ? null : versions.clone();
            return this;
        }

        /**
         * How many connections the client keeps open, in all and to one host. 50 and 10 by default; a client that
         * holds long streams, such as MCP sessions, needs more, or a call waits for a stream to end.
         */
        public Builder connectionLimits(int total, int perHost) {
            this.maxConnections = total;
            this.maxConnectionsPerHost = perHost;
            return this;
        }

        /**
         * Replace the address check. Only this package's tests use it, to let a loopback test server through so the
         * rest of the client (redirects, HTTPS) can be tested.
         */
        Builder refuseOnly(Predicate<InetAddress> refuse) {
            this.refuse = refuse;
            return this;
        }

        public EgressGuardedHttp build() {
            Resolver lookup = resolver;
            boolean allowPrivate = allowPrivateNetworks;
            Predicate<InetAddress> refused = refuse != null ? refuse
                    : address -> EgressUrlValidator.isBlockedAddress(address, allowPrivate);
            DnsResolver checked = new DnsResolver() {
                @Override
                public InetAddress[] resolve(String host) throws UnknownHostException {
                    InetAddress[] addresses = lookup.resolve(host);
                    for (InetAddress address : addresses) {
                        if (refused.test(address)) {
                            throw new BlockedAddressException(host);
                        }
                    }
                    return addresses;
                }

                @Override
                public String resolveCanonicalHostname(String host) {
                    return host;
                }
            };
            PoolingHttpClientConnectionManagerBuilder pool = PoolingHttpClientConnectionManagerBuilder.create()
                    .setDnsResolver(checked)
                    .setDefaultConnectionConfig(ConnectionConfig.custom()
                            .setConnectTimeout(timeout(connectTimeout))
                            .setSocketTimeout(timeout(readTimeout))
                            .build())
                    .setMaxConnTotal(maxConnections)
                    .setMaxConnPerRoute(maxConnectionsPerHost);
            // The default host-name verifier stays in place: setting the context changes only the trust.
            // Without tls(...), the JVM's default context. Apache's own default builds a new context from the
            // trust store files, so a CA that dvara.tls.trusted-certificates added to the default would be missing.
            ClientTlsStrategyBuilder tls = ClientTlsStrategyBuilder.create()
                    .setSslContext(sslContext != null ? sslContext : jvmDefaultContext());
            if (tlsVersions != null) {
                tls.setTlsVersions(tlsVersions);
            }
            pool.setTlsSocketStrategy(tls.buildClassic());
            PoolingHttpClientConnectionManager connections = pool.build();
            HttpClientBuilder builder = HttpClients.custom()
                    .setConnectionManager(connections)
                    .setDefaultRequestConfig(RequestConfig.custom()
                            .setRedirectsEnabled(false)
                            .setResponseTimeout(timeout(readTimeout))
                            .build())
                    .disableRedirectHandling()
                    .disableAutomaticRetries()
                    .disableCookieManagement();
            if (httpsOnly) {
                String message = httpsOnlyMessage;
                // First in the execution chain, so it runs before any connection is opened. A request
                // interceptor would run after the connection, too late to stop a plain-HTTP request.
                builder.addExecInterceptorFirst("https-only", (request, scope, chain) -> {
                    if (!"https".equalsIgnoreCase(request.getScheme())) {
                        throw new HttpException(message);
                    }
                    return chain.proceed(request, scope);
                });
            }
            return new EgressGuardedHttp(builder.build());
        }

        /** The JVM's default {@link SSLContext}, read when the client is built. */
        private static SSLContext jvmDefaultContext() {
            try {
                return SSLContext.getDefault();
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException("the JVM has no default TLS context", e);
            }
        }

        /** {@code null} is no limit. */
        private static Timeout timeout(Duration duration) {
            return duration == null ? Timeout.DISABLED : Timeout.of(duration);
        }
    }
}
