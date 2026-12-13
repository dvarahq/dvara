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
package com.dvarahq.gateway.core.tls;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * Adds an operator's certificate authorities to the JVM's default trust, at start-up, so every client that
 * uses the default trusts them: a console calling the gateway over https (with no trust store of its own), and the gateway calling the control plane's
 * {@code /oauth2/token}. The JVM's own anchors (its {@code cacerts}, or {@code javax.net.ssl.trustStore} when set) stay
 * trusted: these are added, not swapped in.
 *
 * <p>{@code dvara.tls.trusted-certificates} ({@code DVARA_TLS_TRUSTED_CERTIFICATES}): one or more PEM files, comma
 * separated, each with one or more certificates. Unset: nothing changes. A file that cannot be read, or holds no
 * certificate, stops the start, naming it. Runs before any bean, so clients built later use it: the JDK's clients,
 * {@code EgressGuardedHttp} without {@code tls(...)}, and a client that builds its own context with
 * {@link #defaultTrustManagers()}. A client given its own trust store (a provider's or an A2A peer's, {@code dvara.llm-gateway.tls.*}, {@code a2a.tls.*}) is unchanged.
 */
public class TrustedCertificates implements EnvironmentPostProcessor, Ordered {

    public static final String PROPERTY = "dvara.tls.trusted-certificates";

    /**
     * The trust of the JVM's default {@link SSLContext}, for a client that builds its own context (to present
     * a client certificate, or to set TLS versions) but has no trust store of its own: the JVM's anchors plus these
     * certificates while the context installed here is the default. {@code null} otherwise, which
     * {@link SSLContext#init} reads as the trust store files, as before.
     */
    public static TrustManager[] defaultTrustManagers() {
        return JvmDefaultTrust.trustManagers();
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String value = environment.getProperty(PROPERTY, "").trim();
        if (value.isEmpty()) {
            return;
        }
        List<Path> files = Arrays.stream(value.split(",")).map(String::trim).filter(s -> !s.isEmpty())
                .map(Path::of).toList();
        install(load(files));
    }

    /** The certificates in {@code files}, in order. */
    static List<X509Certificate> load(List<Path> files) {
        List<X509Certificate> certificates = new ArrayList<>();
        for (Path file : files) {
            Collection<? extends Certificate> found;
            try (InputStream in = Files.newInputStream(file)) {
                found = CertificateFactory.getInstance("X.509").generateCertificates(in);
            } catch (IOException | GeneralSecurityException e) {
                throw new IllegalStateException(PROPERTY + ": cannot read " + file + ": " + e.getMessage(), e);
            }
            if (found.isEmpty()) {
                throw new IllegalStateException(PROPERTY + ": " + file + " holds no PEM certificate");
            }
            found.forEach(c -> certificates.add((X509Certificate) c));
        }
        return certificates;
    }

    /**
     * Makes the JVM's default {@link SSLContext}, and {@link HttpsURLConnection}'s default socket factory, trust the
     * JVM's own anchors plus {@code extra}.
     */
    static synchronized SSLContext install(List<X509Certificate> extra) {
        try {
            X509TrustManager trust = trust(extra);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[] {trust}, null);
            SSLContext.setDefault(context);
            HttpsURLConnection.setDefaultSSLSocketFactory(context.getSocketFactory());
            JvmDefaultTrust.installed(context, trust);
            return context;
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException(PROPERTY + ": cannot build the trust: " + e.getMessage(), e);
        }
    }

    /** The JVM's own anchors plus {@code extra}, as one trust manager. */
    static X509TrustManager trust(List<X509Certificate> extra) throws GeneralSecurityException, IOException {
        KeyStore anchors = KeyStore.getInstance(KeyStore.getDefaultType());
        anchors.load(null, null);
        int n = 0;
        for (X509Certificate jdk : defaultTrustManager().getAcceptedIssuers()) {
            anchors.setCertificateEntry("jvm-" + n++, jdk);
        }
        n = 0;
        for (X509Certificate added : extra) {
            anchors.setCertificateEntry("dvara-" + n++, added);
        }
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(anchors);
        for (TrustManager manager : factory.getTrustManagers()) {
            if (manager instanceof X509TrustManager x509) {
                return x509;
            }
        }
        throw new GeneralSecurityException("no X.509 trust manager");
    }

    /** The trust the JVM starts with: its {@code cacerts}, or {@code javax.net.ssl.trustStore} when that is set. */
    private static X509TrustManager defaultTrustManager() throws GeneralSecurityException {
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init((KeyStore) null);
        for (TrustManager manager : factory.getTrustManagers()) {
            if (manager instanceof X509TrustManager x509) {
                return x509;
            }
        }
        throw new GeneralSecurityException("the JVM has no X.509 trust manager");
    }

    @Override
    public int getOrder() {
        // After config data, so application.yml and the environment are both visible; before any bean.
        return Ordered.LOWEST_PRECEDENCE - 100;
    }
}
