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
package com.dvarahq.a2a.core.tls;

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.net.EgressGuardedHttp;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import com.dvarahq.gateway.core.tls.JvmDefaultTrust;
import org.springframework.http.client.ClientHttpRequestFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The TLS every connection to an A2A peer uses: the lowest TLS version offered, and the trust each agent's
 * certificate is checked against.
 *
 * <p>An agent with its own trust store ({@code a2a.tls.agents.<agentId>.*}) is checked against that store, together
 * with the JVM trust store unless {@code include-jvm-trust} is false. Every other agent is checked against the JVM
 * trust store. Host-name checking is always on: there is no setting that turns it off. A trust store that cannot be
 * read stops the gateway at startup, naming the agent and the file, rather than failing each hop later.
 *
 * <p>The HTTP clients are built once per trust and timeout, and never follow a redirect. They check the
 * address they connect to: a peer's name that passed the URL check when the agent was saved, but resolves to
 * loopback, link-local or cloud metadata, the any-address or multicast for the call itself, is refused before any
 * connection. Private networks are allowed, as for an in-cluster peer ({@link RegisteredUpstreamEgress}).
 */
public final class A2aPeerTls {

    /** Versions an operator may name as the minimum. */
    static final List<String> VERSIONS = List.of("TLSv1.2", "TLSv1.3");

    private record AgentContext(String workspaceId, SSLContext context, TrustManager[] trustManagers) {
    }

    private final String[] protocols;
    private final SSLContext jvmContext;
    private final Map<String, AgentContext> agents = new LinkedHashMap<>();
    private final Map<String, EgressGuardedHttp> clients = new ConcurrentHashMap<>();
    private final RegisteredUpstreamEgress egress;

    public A2aPeerTls(A2aTlsProperties properties) {
        this(properties, RegisteredUpstreamEgress.STANDARD);
    }

    /** @param egress the address check for every connection to a peer */
    public A2aPeerTls(A2aTlsProperties properties, RegisteredUpstreamEgress egress) {
        this.egress = egress;
        String min = properties.getMinVersion() == null || properties.getMinVersion().isBlank()
                ? "TLSv1.3" : properties.getMinVersion().trim();
        if (!VERSIONS.contains(min)) {
            throw new IllegalStateException("a2a.tls.min-version must be TLSv1.2 or TLSv1.3, not '" + min + "'");
        }
        this.protocols = "TLSv1.3".equals(min) ? new String[] {"TLSv1.3"} : new String[] {"TLSv1.3", "TLSv1.2"};
        // No trust store of its own: the JVM's, with any CA dvara.tls.trusted-certificates added.
        this.jvmContext = context(null, JvmDefaultTrust.trustManagers());
        properties.getAgents().forEach((agentId, trust) -> {
            if (trust == null || trust.getTrustStorePath() == null || trust.getTrustStorePath().isBlank()) {
                throw new IllegalStateException("a2a.tls.agents." + agentId + ".trust-store-path is not set");
            }
            try {
                TrustManager[] trustManagers = trustManagers(trust);
                agents.put(agentId, new AgentContext(blankToNull(trust.getWorkspaceId()),
                        context(null, trustManagers), trustManagers));
            } catch (Exception e) {
                throw new IllegalStateException("The trust store for A2A agent '" + agentId + "' ("
                        + trust.getTrustStorePath() + ") cannot be read: " + e.getMessage(), e);
            }
        });
    }

    /** The protocols offered to a peer, highest first. */
    public List<String> protocols() {
        return List.of(protocols);
    }

    /** True when this agent has its own trust store. */
    public boolean hasOwnTrust(A2aAgent agent) {
        return own(agent) != null;
    }

    /**
     * The HTTP client for connections to this agent. {@code null} agent: the JVM trust store. Redirects are never
     * followed, and the address connected to is checked.
     *
     * @param readTimeout how long to wait for the answer, and between bytes of it; null for no limit
     */
    public EgressGuardedHttp httpClient(A2aAgent agent, Duration connectTimeout, Duration readTimeout) {
        String key = trustKey(agent) + '|' + (connectTimeout == null ? "" : connectTimeout.toMillis())
                + '|' + (readTimeout == null ? "" : readTimeout.toMillis());
        return clients.computeIfAbsent(key, k -> {
            AgentContext own = own(agent);
            return egress.http()
                    .tls(own != null ? own.context() : jvmContext, protocols)
                    .connectTimeout(connectTimeout)
                    .readTimeout(readTimeout)
                    .build();
        });
    }

    /**
     * The HTTP client for connections to this agent that present {@code certificate} on the handshake. The
     * server's certificate is checked exactly as by {@link #httpClient(A2aAgent, Duration, Duration)}: the agent's own
     * trust store when it has one, else the JVM's, with host-name checking. A null certificate is that method.
     *
     * <p>One client per agent, certificate and timeouts, built once. When the agent's credential changes (a rotated
     * certificate or key), the next hop builds a new client and the old one is dropped, so no new hop uses the rotated
     * key. A hop already running on the old client (a stream) finishes on it; the old client is not closed under it.
     */
    public EgressGuardedHttp httpClient(A2aAgent agent, com.dvarahq.gateway.core.net.ClientCertificate certificate,
                                        Duration connectTimeout, Duration readTimeout) {
        if (certificate == null || agent == null) {
            return httpClient(agent, connectTimeout, readTimeout);
        }
        String key = clientKey(agent, certificate) + '|' + (connectTimeout == null ? "" : connectTimeout.toMillis())
                + '|' + (readTimeout == null ? "" : readTimeout.toMillis());
        return cached(clients, key, scope(agent), () -> {
            AgentContext own = own(agent);
            return egress.http()
                    .tls(context(certificate.keyManagers(),
                            own != null ? own.trustManagers() : JvmDefaultTrust.trustManagers()), protocols)
                    .connectTimeout(connectTimeout)
                    .readTimeout(readTimeout)
                    .build();
        }, null);
    }

    /** {@link #requestFactory(A2aAgent, Duration, Duration)} presenting {@code certificate}; null: none. */
    public ClientHttpRequestFactory requestFactory(A2aAgent agent,
                                                   com.dvarahq.gateway.core.net.ClientCertificate certificate,
                                                   Duration connectTimeout, Duration readTimeout) {
        return httpClient(agent, certificate, connectTimeout, readTimeout).requestFactory();
    }

    /**
     * The cache key of a client for this agent and certificate: {@link #trustKey} alone without a
     * certificate; with one, the agent's row and the credential it came from, so a rotation gives a new key.
     */
    public String clientKey(A2aAgent agent, com.dvarahq.gateway.core.net.ClientCertificate certificate) {
        if (certificate == null || agent == null) {
            return trustKey(agent);
        }
        return scope(agent) + certificate.identityKey() + "|" + trustKey(agent);
    }

    /**
     * {@code cache.computeIfAbsent(key, …)}, and when the key belongs to an agent's certificate
     * ({@code scope} not null), first drops that agent's clients for any other certificate, passing each to
     * {@code onEvict}. So a cache holds one certificate per agent, the current one.
     */
    public static <T> T cached(Map<String, T> cache, String key, String scope, java.util.function.Supplier<T> build,
                               java.util.function.Consumer<T> onEvict) {
        T found = cache.get(key);
        if (found != null) {
            return found;
        }
        synchronized (cache) {
            if (scope != null) {
                cache.entrySet().removeIf(e -> {
                    boolean stale = e.getKey().startsWith(scope) && !e.getKey().equals(key);
                    if (stale && onEvict != null) {
                        onEvict.accept(e.getValue());
                    }
                    return stale;
                });
            }
            return cache.computeIfAbsent(key, k -> build.get());
        }
    }

    /** The key prefix of every client that presents one agent's certificate. */
    public static String scope(A2aAgent agent) {
        return "mtls:" + agent.getWorkspaceId() + "/" + (agent.getId() != null ? agent.getId() : agent.getAgentId())
                + ":";
    }

    /** A request factory over {@link #httpClient}, for a {@code RestClient}. */
    public ClientHttpRequestFactory requestFactory(A2aAgent agent, Duration connectTimeout, Duration readTimeout) {
        return httpClient(agent, connectTimeout, readTimeout).requestFactory();
    }

    /** Which trust a connection to this agent uses: the agent id when it has its own, else the JVM's. */
    public String trustKey(A2aAgent agent) {
        return own(agent) != null ? "agent:" + agent.getAgentId() : "jvm";
    }

    private AgentContext own(A2aAgent agent) {
        if (agent == null || agent.getAgentId() == null) {
            return null;
        }
        AgentContext own = agents.get(agent.getAgentId());
        if (own == null || (own.workspaceId() != null && !own.workspaceId().equals(agent.getWorkspaceId()))) {
            return null;
        }
        return own;
    }

    private static SSLContext context(javax.net.ssl.KeyManager[] keyManagers, TrustManager[] trustManagers) {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(keyManagers, trustManagers, null);
            return context;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot create the A2A TLS context: " + e.getMessage(), e);
        }
    }

    private static TrustManager[] trustManagers(A2aTlsProperties.AgentTrust trust) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        int i = 0;
        for (Certificate cert : certificates(trust)) {
            store.setCertificateEntry("agent-" + i++, cert);
        }
        if (i == 0) {
            throw new IllegalStateException("it holds no certificate");
        }
        if (trust.isIncludeJvmTrust()) {
            for (X509Certificate cert : jvmTrust().getAcceptedIssuers()) {
                store.setCertificateEntry("jvm-" + i++, cert);
            }
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(store);
        return tmf.getTrustManagers();
    }

    private static Collection<? extends Certificate> certificates(A2aTlsProperties.AgentTrust trust) throws Exception {
        Path path = Path.of(trust.getTrustStorePath());
        String type = type(trust);
        if ("PEM".equals(type)) {
            try (InputStream in = Files.newInputStream(path)) {
                return CertificateFactory.getInstance("X.509").generateCertificates(in);
            }
        }
        KeyStore store = KeyStore.getInstance(type);
        char[] password = trust.getTrustStorePassword() == null ? null : trust.getTrustStorePassword().toCharArray();
        try (InputStream in = Files.newInputStream(path)) {
            store.load(in, password);
        }
        var certs = new java.util.ArrayList<Certificate>();
        for (String alias : java.util.Collections.list(store.aliases())) {
            if (store.getCertificate(alias) != null) {
                certs.add(store.getCertificate(alias));
            }
        }
        return certs;
    }

    static String type(A2aTlsProperties.AgentTrust trust) {
        if (trust.getTrustStoreType() != null && !trust.getTrustStoreType().isBlank()) {
            String t = trust.getTrustStoreType().trim().toUpperCase(Locale.ROOT);
            if (!List.of("PEM", "JKS", "PKCS12").contains(t)) {
                throw new IllegalStateException("trust-store-type must be PEM, JKS or PKCS12, not '" + t + "'");
            }
            return t;
        }
        String name = trust.getTrustStorePath().toLowerCase(Locale.ROOT);
        if (name.endsWith(".p12") || name.endsWith(".pfx")) {
            return "PKCS12";
        }
        return name.endsWith(".jks") ? "JKS" : "PEM";
    }

    private static X509TrustManager jvmTrust() throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init((KeyStore) null);
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager x) {
                return x;
            }
        }
        throw new IllegalStateException("the JVM has no X.509 trust manager");
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
