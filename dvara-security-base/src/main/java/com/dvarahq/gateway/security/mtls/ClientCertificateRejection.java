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
package com.dvarahq.gateway.security.mtls;

import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.X509Certificate;
import java.time.Instant;

/**
 * One refused client certificate, described well enough to act on.
 *
 * <p>Everything here is read off the certificate the caller presented and the exception PKIX threw.
 * Nothing is inferred, and nothing that is not already on the wire is recorded — a client
 * certificate is a public document the peer sent us unprompted.
 *
 * @param reason     a short stable token, used as the metric tag; see {@link #classify}
 * @param subject    the certificate's subject DN — who claimed to be calling
 * @param issuer     the issuer DN — the CA to check against the truststore
 * @param notBefore  start of the validity window
 * @param notAfter   end of it; the field an operator reads first, because expiry is the common case
 * @param peer       {@code host:port} the connection came from, or {@code "unknown"}: always {@code "unknown"} on
 *                   Tomcat's NIO connector, which gives the trust manager no peer address
 * @param detail     the exception's own message, kept verbatim
 */
public record ClientCertificateRejection(
        String reason,
        String subject,
        String issuer,
        Instant notBefore,
        Instant notAfter,
        String peer,
        String detail) {

    /** Reasons, deliberately few and deliberately stable: they are metric tag values. */
    public static final String EXPIRED = "expired";
    public static final String NOT_YET_VALID = "not_yet_valid";
    public static final String UNTRUSTED_ISSUER = "untrusted_issuer";
    public static final String REVOKED = "revoked";
    public static final String OTHER = "other";

    /** @see #classify */
    private static final int MAX_CAUSE_DEPTH = 16;

    /**
     * Names the failure from the exception chain rather than from its message text.
     *
     * <p>PKIX reports the interesting cases as typed causes — {@link CertificateExpiredException},
     * {@link CertificateNotYetValidException}, and a {@link CertPathValidatorException} carrying a
     * {@link CertPathValidatorException.BasicReason}. Matching on those survives a JDK changing its
     * wording; matching on {@code contains("unable to find valid certification path")} would not,
     * and would fail by silently reclassifying everything as {@link #OTHER}.
     *
     * <p>Expiry is checked <b>before</b> trust. An expired certificate from an unknown CA is both,
     * and expiry is the actionable half — it is the failure that arrives on a schedule and is fixed
     * by reissuing, where the other is fixed by changing the truststore.
     */
    public static String classify(Throwable failure) {
        // Bounded rather than cycle-detecting. The JDK refuses direct self-causation but a longer
        // loop is constructible, and this runs on the handshake path where a spin is an outage. A
        // real PKIX chain is three or four deep; anything past MAX_CAUSE_DEPTH is not a chain we can
        // read, so stopping is the same answer as reaching the end of it.
        Throwable t = failure;
        for (int depth = 0; t != null && depth < MAX_CAUSE_DEPTH; depth++, t = t.getCause()) {
            if (t instanceof CertificateExpiredException) {
                return EXPIRED;
            }
            if (t instanceof CertificateNotYetValidException) {
                return NOT_YET_VALID;
            }
            if (t instanceof CertPathValidatorException cpve
                    && cpve.getReason() instanceof CertPathValidatorException.BasicReason basic) {
                switch (basic) {
                    case EXPIRED -> {
                        return EXPIRED;
                    }
                    case NOT_YET_VALID -> {
                        return NOT_YET_VALID;
                    }
                    case REVOKED -> {
                        return REVOKED;
                    }
                    case UNDETERMINED_REVOCATION_STATUS, INVALID_SIGNATURE, ALGORITHM_CONSTRAINED,
                         UNSPECIFIED -> {
                        return UNTRUSTED_ISSUER;
                    }
                }
            }
        }
        // No typed cause. In practice this is "no trust anchor found", which the JDK raises as a
        // bare CertPathBuilderException — the single most common mTLS misconfiguration, so it is
        // worth naming rather than folding into OTHER.
        return failure != null && String.valueOf(failure.getMessage())
                .contains("unable to find valid certification path")
                ? UNTRUSTED_ISSUER
                : OTHER;
    }

    /** Builds a description from whatever the handshake gave us; any part may legitimately be absent. */
    public static ClientCertificateRejection of(X509Certificate[] chain, String peer,
                                                Throwable failure) {
        X509Certificate leaf = chain == null || chain.length == 0 ? null : chain[0];
        return new ClientCertificateRejection(
                classify(failure),
                leaf == null ? "<no certificate>" : String.valueOf(leaf.getSubjectX500Principal()),
                leaf == null ? "<no certificate>" : String.valueOf(leaf.getIssuerX500Principal()),
                leaf == null ? null : leaf.getNotBefore().toInstant(),
                leaf == null ? null : leaf.getNotAfter().toInstant(),
                peer == null || peer.isBlank() ? "unknown" : peer,
                failure == null ? "" : String.valueOf(failure.getMessage()));
    }
}
