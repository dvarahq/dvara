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

import java.security.GeneralSecurityException;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * The trust of the JVM's default {@link SSLContext} when start-up made one with extra certificate authorities, for a
 * client that builds its own context (to present a client certificate, or to set TLS versions) but has no trust store
 * of its own. Whatever installs such a context records it here; an A2A peer's TLS reads it.
 */
public final class JvmDefaultTrust {

    private record Installed(SSLContext context, X509TrustManager trust) {
    }

    private static volatile Installed installed;

    private JvmDefaultTrust() {
    }

    /** Records the context made the JVM's default and the trust in it. */
    public static void installed(SSLContext context, X509TrustManager trust) {
        installed = new Installed(context, trust);
    }

    /**
     * The recorded trust while its context is still the JVM's default; {@code null} otherwise, which
     * {@link SSLContext#init} reads as the trust store files.
     */
    public static TrustManager[] trustManagers() {
        Installed now = installed;
        try {
            if (now != null && SSLContext.getDefault() == now.context()) {
                return new TrustManager[] {now.trust()};
            }
        } catch (GeneralSecurityException e) {
            // no default context: the trust store files, as SSLContext.init does with null
        }
        return null;
    }
}
