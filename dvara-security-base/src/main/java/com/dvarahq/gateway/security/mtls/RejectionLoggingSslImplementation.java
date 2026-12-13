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

import org.apache.tomcat.util.net.SSLHostConfigCertificate;
import org.apache.tomcat.util.net.SSLUtil;
import org.apache.tomcat.util.net.jsse.JSSEImplementation;
import org.apache.tomcat.util.net.jsse.JSSEUtil;

import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * Tomcat's own JSSE stack, with the trust managers wrapped so a refusal is recorded.
 *
 * <p><b>This must be a public class with a no-argument constructor</b>: Tomcat resolves it
 * reflectively from {@code SSLHostConfig.sslImplementationName}, which is the only injection point
 * the connector offers.
 *
 * <h2>Why this seam, and not the two obvious alternatives</h2>
 *
 * <p>The failure being fixed happens inside the TLS handshake, below the servlet container, so no
 * filter, listener or Spring Security rule can see it. Tomcat's own record of it is a single DEBUG
 * line on {@code NioEndpoint$SocketProcessor} reading <em>"Handshake failed for client connection
 * from IP address [x] and port [y]"</em> — no subject, no issuer, no reason — so raising that
 * logger answers none of the operator's questions while making the connector very loud.
 *
 * <p>{@code SSLHostConfig.trustManagerClassName} was the other candidate and is worse: Tomcat then
 * uses that class <em>instead of</em> the trust managers it builds from the configured truststore,
 * so it means reimplementing PKIX validation to add a log line. Overriding
 * {@link JSSEUtil#getTrustManagers()} keeps Tomcat's construction exactly as it is and only decorates
 * the result, which is why the wrapper below can be understood in isolation.
 *
 * <p>{@code SSLUtilBase.createSSLContext} is {@code final} but calls {@code getTrustManagers()}
 * virtually, which is what makes the override effective.
 */
public class RejectionLoggingSslImplementation extends JSSEImplementation {

    /**
     * Wraps a trust manager so the certificates it refuses are logged and counted, exactly as on a
     * connector this class decorates. It is for a connector that builds its own trust managers.
     */
    public static X509ExtendedTrustManager logging(X509ExtendedTrustManager delegate) {
        return new RejectionLoggingTrustManager(delegate);
    }

    @Override
    public SSLUtil getSSLUtil(SSLHostConfigCertificate certificate) {
        return new RejectionLoggingJsseUtil(certificate);
    }

    /** Tomcat's {@link JSSEUtil}, decorating only what it returns. */
    static final class RejectionLoggingJsseUtil extends JSSEUtil {

        RejectionLoggingJsseUtil(SSLHostConfigCertificate certificate) {
            super(certificate);
        }

        @Override
        public TrustManager[] getTrustManagers() throws Exception {
            TrustManager[] managers = super.getTrustManagers();
            if (managers == null) {
                // No truststore configured: the connector does not validate client certificates at
                // all, so there is nothing to observe. Returning null unchanged is what tells Tomcat
                // to fall back to the platform default, and substituting an empty array here would
                // change the connector's behaviour to add logging — the wrong trade in any direction.
                return null;
            }
            TrustManager[] wrapped = new TrustManager[managers.length];
            for (int i = 0; i < managers.length; i++) {
                // A manager that is not an X509ExtendedTrustManager is passed through untouched.
                // Wrapping one in the extended type would be claiming context it cannot honour.
                wrapped[i] = managers[i] instanceof X509ExtendedTrustManager extended
                        ? new RejectionLoggingTrustManager(extended)
                        : managers[i];
            }
            return wrapped;
        }
    }
}
