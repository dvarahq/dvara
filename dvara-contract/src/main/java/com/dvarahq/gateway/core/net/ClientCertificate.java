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

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A client certificate and its private key, read from one stored credential, for a TLS connection that
 * authenticates the gateway to an upstream with mutual TLS.
 *
 * <p>The credential holds either PEM text (one or more {@code CERTIFICATE} blocks and one {@code PRIVATE KEY}, or
 * {@code RSA PRIVATE KEY}, block, in any order; line breaks may be missing, as when the text was pasted into a
 * one-line field) or a PKCS12 file in base64 with no password. The leaf certificate is the one whose public key
 * matches the private key; the others are sent as its chain.
 *
 * <p>{@link #toString()} names the certificate by fingerprint and subject. The key is never printed, logged or
 * recorded: {@link #sha256()} is the fingerprint of the leaf certificate's DER encoding, the value {@code openssl x509
 * -fingerprint -sha256} prints, without colons, in lower case.
 */
public final class ClientCertificate {

    /** Why a credential is not a usable client certificate. The message names the reason, never the content. */
    public static final class Invalid extends Exception {
        private final String reason;

        Invalid(String reason, String message) {
            super(message);
            this.reason = reason;
        }

        /** A short machine-readable reason: {@code unreadable}, {@code no_certificate}, {@code no_private_key},
         *  {@code key_mismatch}, {@code unsupported_key}. */
        public String reason() {
            return reason;
        }
    }

    private static final Pattern PEM = Pattern.compile(
            "-----BEGIN ([A-Z0-9 ]+)-----(.*?)-----END \\1-----", Pattern.DOTALL);

    private final List<X509Certificate> chain;
    private final PrivateKey key;
    private final String sha256;
    private final String identityKey;

    private ClientCertificate(List<X509Certificate> chain, PrivateKey key, String identityKey) {
        this.chain = List.copyOf(chain);
        this.key = key;
        this.sha256 = sha256Hex(encoded(chain.getFirst()));
        this.identityKey = identityKey;
    }

    /**
     * Reads a client certificate from a credential value.
     *
     * @throws Invalid when it holds no certificate, no key, a key no certificate matches, or cannot be read
     */
    public static ClientCertificate parse(String value) throws Invalid {
        if (value == null || value.isBlank()) {
            throw new Invalid("no_certificate", "the credential is empty");
        }
        String identityKey = sha256Hex(value.getBytes(StandardCharsets.UTF_8));
        String text = value.strip();
        if (text.contains("-----BEGIN")) {
            return fromPem(text, identityKey);
        }
        return fromPkcs12(text, identityKey);
    }

    private static ClientCertificate fromPem(String text, String identityKey) throws Invalid {
        List<X509Certificate> certs = new ArrayList<>();
        PrivateKey key = null;
        Matcher m = PEM.matcher(text);
        while (m.find()) {
            String type = m.group(1);
            byte[] der;
            try {
                der = Base64.getMimeDecoder().decode(m.group(2).replaceAll("\\s", ""));
            } catch (IllegalArgumentException e) {
                throw new Invalid("unreadable", "a " + type + " block is not valid base64");
            }
            switch (type) {
                case "CERTIFICATE" -> certs.add(certificate(der));
                case "PRIVATE KEY" -> key = privateKey(der);
                case "RSA PRIVATE KEY" -> key = privateKey(pkcs1ToPkcs8(der));
                case "ENCRYPTED PRIVATE KEY" -> throw new Invalid("unsupported_key",
                        "the private key is encrypted; store it unencrypted (the credential itself is encrypted)");
                case "EC PRIVATE KEY" -> throw new Invalid("unsupported_key",
                        "convert the EC key to PKCS8 (openssl pkcs8 -topk8 -nocrypt)");
                default -> { /* other blocks (parameters, CSRs) are ignored */ }
            }
        }
        return assemble(certs, key, identityKey);
    }

    private static ClientCertificate fromPkcs12(String text, String identityKey) throws Invalid {
        byte[] bytes;
        try {
            bytes = Base64.getMimeDecoder().decode(text.replaceAll("\\s", ""));
        } catch (IllegalArgumentException e) {
            throw new Invalid("unreadable", "the credential is neither PEM nor a base64 PKCS12 file");
        }
        // an empty password first: a file exported with no password often has its certificates encrypted under ""
        for (char[] password : new char[][] {new char[0], null}) {
            try {
                KeyStore store = KeyStore.getInstance("PKCS12");
                store.load(new ByteArrayInputStream(bytes), password);
                for (String alias : Collections.list(store.aliases())) {
                    if (store.isKeyEntry(alias)
                            && store.getKey(alias, password == null ? new char[0] : password) instanceof PrivateKey pk) {
                        List<X509Certificate> certs = new ArrayList<>();
                        Certificate[] chain = store.getCertificateChain(alias);
                        if (chain != null) {
                            for (Certificate c : chain) {
                                certs.add((X509Certificate) c);
                            }
                        }
                        if (certs.isEmpty()) {
                            break;   // the certificates did not decrypt with this password
                        }
                        return assemble(certs, pk, identityKey);
                    }
                }
                throw new Invalid("no_private_key", "the PKCS12 file holds no private key");
            } catch (Invalid e) {
                throw e;
            } catch (Exception e) {
                // try the next password; a protected file fails both
            }
        }
        throw new Invalid("unreadable",
                "the credential is neither PEM nor a PKCS12 file without a password");
    }

    private static ClientCertificate assemble(List<X509Certificate> certs, PrivateKey key, String identityKey)
            throws Invalid {
        if (certs.isEmpty()) {
            throw new Invalid("no_certificate", "the credential holds no certificate");
        }
        if (key == null) {
            throw new Invalid("no_private_key", "the credential holds no private key");
        }
        X509Certificate leaf = null;
        for (X509Certificate c : certs) {
            if (matches(key, c)) {
                leaf = c;
                break;
            }
        }
        if (leaf == null) {
            throw new Invalid("key_mismatch", "the private key does not belong to any certificate in the credential");
        }
        List<X509Certificate> ordered = new ArrayList<>();
        ordered.add(leaf);
        for (X509Certificate c : certs) {
            if (c != leaf) {
                ordered.add(c);
            }
        }
        return new ClientCertificate(ordered, key, identityKey);
    }

    /** The leaf certificate first, then the rest of the chain as the credential gave it. */
    public List<X509Certificate> chain() {
        return chain;
    }

    /** The leaf certificate. */
    public X509Certificate leaf() {
        return chain.getFirst();
    }

    /** SHA-256 of the leaf certificate's DER encoding, lower-case hex without separators. */
    public String sha256() {
        return sha256;
    }

    /**
     * SHA-256 of the whole credential value: changes when the key or the chain changes, even if the leaf does not.
     * Kept in memory only, to tell one identity from another; never recorded.
     */
    public String identityKey() {
        return identityKey;
    }

    public String subject() {
        return leaf().getSubjectX500Principal().getName();
    }

    public String issuer() {
        return leaf().getIssuerX500Principal().getName();
    }

    public Instant notBefore() {
        return leaf().getNotBefore().toInstant();
    }

    public Instant notAfter() {
        return leaf().getNotAfter().toInstant();
    }

    /** True when the leaf certificate is outside its validity period at {@code now}. */
    public boolean isOutsideValidity(Instant now) {
        return now.isBefore(notBefore()) || now.isAfter(notAfter());
    }

    /** True when the leaf certificate expires within {@code window} of {@code now} (or already has). */
    public boolean expiresWithin(Duration window, Instant now) {
        return !now.plus(window).isBefore(notAfter());
    }

    /** Key managers that present this certificate, for an {@code SSLContext}. */
    public KeyManager[] keyManagers() {
        try {
            char[] password = Base64.getEncoder().encodeToString(new SecureRandom().generateSeed(18)).toCharArray();
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(null, null);
            store.setKeyEntry("client", key, password, chain.toArray(new Certificate[0]));
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(store, password);
            return kmf.getKeyManagers();
        } catch (Exception e) {
            throw new IllegalStateException("Cannot load the client certificate " + sha256 + ": " + e.getMessage(), e);
        }
    }

    @Override
    public String toString() {
        return "ClientCertificate[sha256=" + sha256 + ", subject=" + subject() + ", notAfter=" + notAfter() + "]";
    }

    private static X509Certificate certificate(byte[] der) throws Invalid {
        try {
            return (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(der));
        } catch (Exception e) {
            throw new Invalid("unreadable", "a CERTIFICATE block is not an X.509 certificate");
        }
    }

    private static PrivateKey privateKey(byte[] pkcs8) throws Invalid {
        for (String algorithm : List.of("RSA", "EC", "Ed25519", "Ed448", "RSASSA-PSS")) {
            try {
                return KeyFactory.getInstance(algorithm).generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
            } catch (Exception e) {
                // not this algorithm
            }
        }
        throw new Invalid("unsupported_key", "the private key is not an RSA, EC or EdDSA key in PKCS8");
    }

    private static boolean matches(PrivateKey key, X509Certificate cert) {
        byte[] probe = "dvara-client-certificate-check".getBytes(StandardCharsets.UTF_8);
        String algorithm = switch (key.getAlgorithm()) {
            case "RSA" -> "SHA256withRSA";
            case "EC" -> "SHA256withECDSA";
            case "Ed25519", "EdDSA" -> "Ed25519";
            case "Ed448" -> "Ed448";
            default -> null;
        };
        if (algorithm == null) {
            return false;
        }
        try {
            Signature signer = Signature.getInstance(algorithm);
            signer.initSign(key);
            signer.update(probe);
            byte[] signature = signer.sign();
            Signature verifier = Signature.getInstance(algorithm);
            verifier.initVerify(cert.getPublicKey());
            verifier.update(probe);
            return verifier.verify(signature);
        } catch (Exception e) {
            return false;
        }
    }

    /** Wraps a PKCS1 RSAPrivateKey in a PKCS8 PrivateKeyInfo, so the JDK can read it. */
    static byte[] pkcs1ToPkcs8(byte[] pkcs1) {
        byte[] version = {0x02, 0x01, 0x00};
        byte[] algorithm = {0x30, 0x0d, 0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01,
                0x01, 0x01, 0x05, 0x00};
        byte[] octets = tlv(0x04, pkcs1);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(version);
        body.writeBytes(algorithm);
        body.writeBytes(octets);
        return tlv(0x30, body.toByteArray());
    }

    private static byte[] tlv(int tag, byte[] value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        int len = value.length;
        if (len < 0x80) {
            out.write(len);
        } else if (len < 0x100) {
            out.write(0x81);
            out.write(len);
        } else if (len < 0x10000) {
            out.write(0x82);
            out.write(len >> 8);
            out.write(len & 0xff);
        } else {
            out.write(0x83);
            out.write(len >> 16);
            out.write((len >> 8) & 0xff);
            out.write(len & 0xff);
        }
        out.writeBytes(value);
        return out.toByteArray();
    }

    private static byte[] encoded(X509Certificate cert) {
        try {
            return cert.getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException("Cannot encode the client certificate", e);
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
