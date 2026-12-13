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

import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

/**
 * The real trust manager, plus a log line when it says no.
 *
 * <p><b>It decides nothing.</b> Every method delegates, and the only added behaviour is on the
 * exception path: describe what was refused, then rethrow the original exception untouched. So the
 * handshake outcome is byte-identical to the unwrapped manager, and a defect in this class can cost
 * a log line — never admit a certificate PKIX refused.
 *
 * <h2>Why {@link X509ExtendedTrustManager} rather than {@code X509TrustManager}</h2>
 *
 * <p>JSSE accepts a plain {@code X509TrustManager} by wrapping it in an adapter that drops the
 * {@link Socket} / {@link SSLEngine} context — which silently disables algorithm constraints and
 * endpoint identification. Wrapping a manager in something weaker than itself, to add logging, would
 * be a security regression bought with observability. Extending the wider type keeps every
 * overload intact, and it is where a peer address would come from: the socket knows it, and an
 * engine created with a peer host and port knows it.
 *
 * <p><b>On the control plane's connector it does not.</b> Tomcat's NIO endpoint creates each
 * {@link SSLEngine} with no peer host or port and offers no other way to reach the connection's
 * address during the handshake, so every rejection is logged with {@code peer=unknown}. Carrying it
 * through would mean replacing Tomcat's endpoint classes for one log field; the other fields and the
 * counter are unaffected. The documentation says so, and where to find the source address instead.
 */
final class RejectionLoggingTrustManager extends X509ExtendedTrustManager {

    private final X509ExtendedTrustManager delegate;

    RejectionLoggingTrustManager(X509ExtendedTrustManager delegate) {
        this.delegate = delegate;
    }

    // -- client certificates: the surface this exists for -------------------------------------

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType)
            throws CertificateException {
        try {
            delegate.checkClientTrusted(chain, authType);
        } catch (CertificateException e) {
            record(chain, null, e);
            throw e;
        }
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
            throws CertificateException {
        try {
            delegate.checkClientTrusted(chain, authType, socket);
        } catch (CertificateException e) {
            record(chain, peerOf(socket), e);
            throw e;
        }
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
            throws CertificateException {
        try {
            delegate.checkClientTrusted(chain, authType, engine);
        } catch (CertificateException e) {
            record(chain, peerOf(engine), e);
            throw e;
        }
    }

    // -- server certificates: delegated unchanged, and not recorded ---------------------------
    //
    // This manager is installed on a server connector, so these are only reached if the same
    // SSLContext is ever used to open an outbound connection. Counting that under a metric named
    // for inbound client-certificate rejections would report the wrong thing, so it stays silent.

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType)
            throws CertificateException {
        delegate.checkServerTrusted(chain, authType);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
            throws CertificateException {
        delegate.checkServerTrusted(chain, authType, socket);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
            throws CertificateException {
        delegate.checkServerTrusted(chain, authType, engine);
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return delegate.getAcceptedIssuers();
    }

    private static void record(X509Certificate[] chain, String peer, CertificateException cause) {
        ClientCertificateRejectionRecorder.record(
                ClientCertificateRejection.of(chain, peer, cause));
    }

    private static String peerOf(Socket socket) {
        return socket == null || socket.getRemoteSocketAddress() == null
                ? null
                : String.valueOf(socket.getRemoteSocketAddress());
    }

    private static String peerOf(SSLEngine engine) {
        if (engine == null || engine.getPeerHost() == null) {
            return null;
        }
        return engine.getPeerHost() + ":" + engine.getPeerPort();
    }
}
