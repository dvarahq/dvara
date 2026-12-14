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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayOutputStream;
import java.io.StringWriter;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Test PKI for mutual TLS: CAs, certificates and keys made with Bouncy Castle, PEM and PKCS12 encodings of
 * them, and an HTTPS server on localhost that requires a client certificate from one CA.
 */
public final class TestPki {

    private static final AtomicLong SERIAL = new AtomicLong(System.currentTimeMillis());

    private TestPki() {
    }

    /** A key pair and the certificate it signed or was issued. */
    public record Issued(KeyPair keys, X509Certificate cert) {
    }

    public static KeyPair ec() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(256);
        return g.generateKeyPair();
    }

    public static KeyPair rsa() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        return g.generateKeyPair();
    }

    public static Issued ca(String cn) throws Exception {
        KeyPair keys = ec();
        return new Issued(keys, cert("CN=" + cn, keys, "CN=" + cn, keys.getPrivate(), null, true,
                Instant.now().minusSeconds(60), Instant.now().plus(Duration.ofDays(2))));
    }

    /** A leaf certificate for {@code keys}, issued by {@code issuer}, valid between the two instants. */
    public static Issued leaf(String cn, KeyPair keys, Issued issuer, String dnsName, Instant from, Instant until)
            throws Exception {
        String issuerDn = issuer.cert().getSubjectX500Principal().getName();
        return new Issued(keys, cert("CN=" + cn, keys, issuerDn, issuer.keys().getPrivate(), dnsName, false, from,
                until));
    }

    public static Issued leaf(String cn, Issued issuer) throws Exception {
        return leaf(cn, ec(), issuer, null, Instant.now().minusSeconds(60), Instant.now().plus(Duration.ofDays(1)));
    }

    private static X509Certificate cert(String subject, KeyPair keys, String issuer, PrivateKey signer,
                                        String dnsName, boolean isCa, Instant from, Instant until) throws Exception {
        var builder = new JcaX509v3CertificateBuilder(new X500Name(issuer), BigInteger.valueOf(SERIAL.incrementAndGet()),
                Date.from(from), Date.from(until), new X500Name(subject), keys.getPublic());
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(isCa));
        if (dnsName != null) {
            builder.addExtension(Extension.subjectAlternativeName, false,
                    new GeneralNames(new GeneralName(GeneralName.dNSName, dnsName)));
        }
        String alg = signer.getAlgorithm().equals("RSA") ? "SHA256withRSA" : "SHA256withECDSA";
        return new JcaX509CertificateConverter().getCertificate(
                builder.build(new JcaContentSignerBuilder(alg).build(signer)));
    }

    /** PEM: each certificate, then the key as PKCS#8 ({@code PRIVATE KEY}). */
    public static String pem(PrivateKey key, X509Certificate... certs) {
        StringBuilder out = new StringBuilder();
        for (X509Certificate c : certs) {
            out.append(block("CERTIFICATE", encoded(c)));
        }
        if (key != null) {
            out.append(block("PRIVATE KEY", key.getEncoded()));
        }
        return out.toString();
    }

    /** The key in its traditional OpenSSL form ({@code RSA PRIVATE KEY} for RSA). */
    public static String traditionalKeyPem(KeyPair keys) throws Exception {
        StringWriter w = new StringWriter();
        try (JcaPEMWriter pw = new JcaPEMWriter(w)) {
            pw.writeObject(keys);
        }
        return w.toString();
    }

    public static String block(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der)
                + "\n-----END " + type + "-----\n";
    }

    /** A PKCS12 file holding the key and chain, in base64; null password protects nothing. */
    public static String pkcs12(PrivateKey key, char[] password, X509Certificate... chain) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setKeyEntry("client", key, password == null ? new char[0] : password, chain);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        store.store(out, password == null ? new char[0] : password);
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }

    private static byte[] encoded(X509Certificate c) {
        try {
            return c.getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * An HTTPS server on localhost, with a certificate for {@code localhost} from {@code serverCa}, that requires
     * a client certificate issued by {@code clientCa}. A handshake without one, or with one from another CA, fails.
     * {@code seen} gets the subject of each request's client certificate.
     */
    public static HttpsServer mtlsServer(Issued serverCa, Issued clientCa, String path, HttpHandler handler,
                                         Consumer<String> seen) throws Exception {
        Issued server = leaf("localhost", ec(), serverCa, "localhost", Instant.now().minusSeconds(60),
                Instant.now().plus(Duration.ofDays(1)));
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry("peer", server.keys().getPrivate(), new char[0],
                new X509Certificate[] {server.cert(), serverCa.cert()});
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, new char[0]);
        KeyStore ts = KeyStore.getInstance("PKCS12");
        ts.load(null, null);
        ts.setCertificateEntry("client-ca", clientCa.cert());
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ts);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);

        HttpsServer https = HttpsServer.create(new InetSocketAddress("localhost", 0), 0);
        https.setHttpsConfigurator(new HttpsConfigurator(context) {
            @Override
            public void configure(HttpsParameters params) {
                var p = context.getDefaultSSLParameters();
                p.setNeedClientAuth(true);
                params.setSSLParameters(p);
            }
        });
        https.createContext(path, exchange -> {
            seen.accept(subject(exchange));
            handler.handle(exchange);
        });
        https.start();
        return https;
    }

    private static String subject(HttpExchange exchange) {
        try {
            var certs = ((HttpsExchange) exchange).getSSLSession().getPeerCertificates();
            return ((X509Certificate) certs[0]).getSubjectX500Principal().getName();
        } catch (SSLPeerUnverifiedException e) {
            return "-";
        }
    }

    /** All certificates as one PEM file, for a trust store. */
    public static String pemCertificates(List<X509Certificate> certs) {
        return pem(null, certs.toArray(new X509Certificate[0]));
    }
}
