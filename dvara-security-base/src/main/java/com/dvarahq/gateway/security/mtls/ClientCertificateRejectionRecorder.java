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

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Where a refused client certificate is written down.
 *
 * <p>Two outputs, because they answer different questions. The <b>log line</b> answers "why is this
 * pod locked out", once, with the subject, the issuer and the validity window. The <b>counter</b>
 * {@code dvara_internal_mtls_rejections_total{reason}} answers "is this happening across the fleet",
 * which is how a certificate about to expire everywhere shows up as a rising rate before it becomes
 * an outage — and how repeated probing of {@code /internal/**} becomes alertable at all.
 *
 * <h2>Why the registry arrives through a static</h2>
 *
 * <p>Tomcat instantiates an {@code SSLImplementation} reflectively, by class name, with a no-argument
 * constructor. Nothing on that path can be given a Spring bean, so the alternative to a static is no
 * metric at all. {@link #bind} is called once by the auto-configuration; until it is, rejections are
 * still <b>logged</b> — the log is the half that must never depend on wiring, since an install with
 * no metrics stack is exactly the one whose operator will be reading logs.
 *
 * <p>The state is deliberately not a Spring bean holder with a getter: there is no context to look
 * it up from at the point of use.
 */
public final class ClientCertificateRejectionRecorder {

    /**
     * Logged against the authorization configurer's own package, not Tomcat's, so an operator turns
     * this on — or greps for it — in the same place as everything else about {@code /internal}.
     */
    private static final Logger log =
            LoggerFactory.getLogger(ClientCertificateRejectionRecorder.class);

    private static final String METRIC = "dvara.internal.mtls.rejections";

    private static volatile MeterRegistry registry;

    private ClientCertificateRejectionRecorder() {
    }

    /** Called once at startup. Passing {@code null} detaches, which is what tests want. */
    public static void bind(MeterRegistry meterRegistry) {
        registry = meterRegistry;
    }

    /**
     * Records one rejection.
     *
     * <p><b>WARN, not ERROR.</b> A rejected certificate is the connector working correctly, and the
     * server is not in trouble — the caller is. ERROR would make a correctly-defended surface look
     * like a fault, and this repository already has a standing complaint about {@code level=ERROR}
     * ceasing to mean anything.
     *
     * <p>Never throws. It sits on the handshake path, and an accounting failure must not become a
     * connection failure — the outcome of the handshake is decided by PKIX and is already settled by
     * the time this runs.
     */
    public static void record(ClientCertificateRejection rejection) {
        try {
            log.warn("Client certificate rejected on the TLS handshake: reason={} subject=[{}] "
                            + "issuer=[{}] validity=[{} .. {}] peer={} detail={}",
                    rejection.reason(), rejection.subject(), rejection.issuer(),
                    rejection.notBefore(), rejection.notAfter(), rejection.peer(),
                    rejection.detail());

            MeterRegistry current = registry;
            if (current != null) {
                Counter.builder(METRIC)
                        .description("Client certificates refused during the TLS handshake")
                        .tag("reason", rejection.reason())
                        .register(current)
                        .increment();
            }
        } catch (RuntimeException e) {
            log.debug("Could not record a client-certificate rejection", e);
        }
    }
}
