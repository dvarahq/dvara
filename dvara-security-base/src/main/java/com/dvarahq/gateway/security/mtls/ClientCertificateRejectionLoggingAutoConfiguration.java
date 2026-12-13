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

import io.micrometer.core.instrument.MeterRegistry;
import org.apache.catalina.startup.Tomcat;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.jsse.JSSEImplementation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.tomcat.TomcatConnectorCustomizer;
import org.springframework.context.annotation.Bean;

/**
 * Makes a refused client certificate leave a trace.
 *
 * <p>the control plane refuses bad certificates on {@code /internal/**} correctly and, before this, said
 * nothing at all when it did — measured on {@code 1.7.0-rc13}, an expired certificate, one from an
 * untrusted CA and a self-signed one each aborted the handshake with zero server-side log lines at
 * the shipped level.
 *
 * <p>Two things follow from that silence. Diagnosing a locked-out pod becomes guesswork, because the
 * pod side only knows that its bundle is stale and the control plane — the only party that knows
 * <em>why</em> — has thrown the answer away. And repeated probing of the surface carrying signed
 * config bundles and per-workspace PII DEKs is invisible, so it cannot be alerted on. Note the
 * asymmetry that makes this easy to miss: a request with <b>no</b> certificate reaches the
 * application and gets a clean {@code 403}, while a request with a <b>bad</b> one is refused in the
 * TLS layer and vanishes. The weaker attempt was the one leaving evidence.
 *
 * <h2>It follows the connector, not {@code dvara.internal.mtls.enabled}</h2>
 *
 * <p>The rejection happens in the handshake, so it happens whenever the connector is configured to
 * validate client certificates — whether or not the authorization rule for {@code /internal} is
 * switched on. Gating this on that property would leave exactly one configuration silent: a
 * connector requesting certificates on an install that has not enabled the surface yet, which is the
 * state a fleet is in <em>while it is being rolled out</em>, and so the state in which certificate
 * problems are most likely and least expected.
 *
 * <p>Opt out with {@code dvara.internal.mtls.log-rejections=false}. There is no reason to, but a
 * connector-level customization should always be removable without editing an image.
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass({Tomcat.class, AbstractHttp11Protocol.class})
@ConditionalOnProperty(name = "dvara.internal.mtls.log-rejections", matchIfMissing = true)
public class ClientCertificateRejectionLoggingAutoConfiguration {

    private static final Logger log =
            LoggerFactory.getLogger(ClientCertificateRejectionLoggingAutoConfiguration.class);

    /**
     * @param meterRegistry optional on purpose — the log half must work on an install with no
     *                      metrics stack, which is precisely the install whose operator reads logs
     */
    @Bean
    public TomcatConnectorCustomizer clientCertificateRejectionLoggingCustomizer(
            ObjectProvider<MeterRegistry> meterRegistry) {

        ClientCertificateRejectionRecorder.bind(meterRegistry.getIfAvailable());

        return connector -> {
            if (!(connector.getProtocolHandler() instanceof AbstractHttp11Protocol<?> protocol)) {
                return;
            }
            SSLHostConfig[] configs = protocol.findSslHostConfigs();
            if (configs == null || configs.length == 0) {
                // A plaintext connector. Nothing presents a certificate to it, so there is nothing
                // to refuse and nothing to say.
                return;
            }

            String configured = protocol.getSslImplementationName();
            if (configured != null && !JSSEImplementation.class.getName().equals(configured)) {
                // Somebody chose a different TLS stack — OpenSSL or the FFM binding. Ours decorates
                // JSSE specifically, so replacing theirs would swap their whole implementation to
                // gain a log line. Say so and leave it: an unexplained protocol change is worse than
                // the silence this fixes.
                log.info("Client-certificate rejections will not be logged on port {}: the connector "
                        + "uses SSL implementation [{}], and the rejection logging decorates JSSE.",
                        connector.getPort(), configured);
                return;
            }

            protocol.setSslImplementationName(
                    RejectionLoggingSslImplementation.class.getName());
            log.debug("Client-certificate rejections will be logged for {} TLS host config(s) on "
                    + "connector port {}", configs.length, connector.getPort());
        };
    }
}
