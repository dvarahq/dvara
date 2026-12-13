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

import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Base64;

/**
 * Checks an MCP server's TLS key against its pin: the SHA-256 of the server certificate's
 * SubjectPublicKeyInfo, in base64, the value {@code openssl x509 -pubkey | openssl pkey -pubin -outform der |
 * openssl dgst -sha256 -binary | base64} prints.
 *
 * <p>The certificate is first checked as usual, by the trust store, with the host name; the pin is checked after, so a
 * pin narrows trust and never widens it. A pin on the key, not the certificate, survives a renewal that keeps the key.
 */
final class TlsKeyPinTrustManager extends X509ExtendedTrustManager {

    /** Why a handshake failed: the key was not the pinned one. Carries what it was. */
    static final class Mismatch extends CertificateException {
        final String found;

        Mismatch(String found) {
            super("the server's TLS key is not the pinned one");
            this.found = found;
        }
    }

    private final X509ExtendedTrustManager base;
    private final String pin;
    private final java.util.function.Consumer<String> seen;

    TlsKeyPinTrustManager(X509TrustManager base, String pin) {
        this(base, pin, found -> { });
    }

    /**
     * @param seen told the key each checked handshake found, or null when it was the pinned one. A client that tries
     *             each address of a host reports the last address's failure, which may not be this one, so the
     *             finding is kept beside the exception ({@link GuardedJdkHttpClient.Clients#lastMismatch}).
     */
    TlsKeyPinTrustManager(X509TrustManager base, String pin, java.util.function.Consumer<String> seen) {
        if (!(base instanceof X509ExtendedTrustManager extended)) {
            throw new IllegalArgumentException("an X509ExtendedTrustManager is needed, so host names are checked");
        }
        this.base = extended;
        this.pin = pin;
        this.seen = seen;
    }

    /** The pin of a certificate's key: base64 of the SHA-256 of its SubjectPublicKeyInfo. */
    static String keyPin(X509Certificate certificate) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(certificate.getPublicKey().getEncoded());
            return Base64.getEncoder().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void checkPin(X509Certificate[] chain) throws CertificateException {
        String found = chain == null || chain.length == 0 ? "none" : keyPin(chain[0]);
        if (!MessageDigest.isEqual(found.getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                pin.getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
            seen.accept(found);
            throw new Mismatch(found);
        }
        seen.accept(null);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
            throws CertificateException {
        base.checkServerTrusted(chain, authType, socket);
        checkPin(chain);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
            throws CertificateException {
        base.checkServerTrusted(chain, authType, engine);
        checkPin(chain);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        base.checkServerTrusted(chain, authType);
        checkPin(chain);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
            throws CertificateException {
        base.checkClientTrusted(chain, authType, socket);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
            throws CertificateException {
        base.checkClientTrusted(chain, authType, engine);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        base.checkClientTrusted(chain, authType);
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return base.getAcceptedIssuers();
    }

    /** The mismatch behind a failed connection, or null. */
    static Mismatch find(Throwable failure) {
        java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        java.util.ArrayDeque<Throwable> todo = new java.util.ArrayDeque<>();
        if (failure != null) {
            todo.add(failure);
        }
        while (!todo.isEmpty()) {
            Throwable t = todo.poll();
            if (!seen.add(t)) {
                continue;
            }
            if (t instanceof Mismatch m) {
                return m;
            }
            if (t.getCause() != null) {
                todo.add(t.getCause());
            }
            java.util.Collections.addAll(todo, t.getSuppressed());
        }
        return null;
    }
}
