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

import com.fasterxml.jackson.core.JsonProcessingException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.client.RestClientResponseException;

import javax.net.ssl.SSLException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertificateException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeoutException;

/**
 * Says in a sentence we wrote why a call to an MCP server failed.
 *
 * <p>the control plane shows the reason for a failed tool sync or health check to the person who asked,
 * and in the workspace pages that person is a workspace user. A library's own message can name an internal
 * address, a certificate path or a stack detail, so it is never echoed. The failure is recognised
 * by the types in its cause chain and described in our words; the full exception goes to the log.
 *
 * <p>A failure that matches nothing gets a general sentence. That is vaguer than it could be, and
 * safe.
 */
public final class UpstreamFailureReason {

    private static final int MAX_CAUSES = 16;

    private UpstreamFailureReason() {
    }

    /**
     * The reason to show for a failed call to an MCP server.
     *
     * @param failure the caught exception; {@code null} gets the general sentence
     * @return a sentence with no text taken from the exception
     */
    public static String describe(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        int depth = 0;
        for (Throwable t = failure; t != null && depth < MAX_CAUSES && seen.add(t); t = t.getCause(), depth++) {
            if (t instanceof RestClientResponseException response) {
                return "the MCP server answered HTTP " + response.getStatusCode().value();
            }
            if (t instanceof StatelessMcpClient.HttpStatusException status) {
                // A 2026-07-28 call answered with a status and no JSON-RPC body.
                return "the MCP server answered HTTP " + status.status();
            }
            if (t instanceof StatelessMcpClient.UnreadableAnswer) {
                return "the MCP server's answer could not be read";
            }
            if (t instanceof com.dvarahq.gateway.core.net.EgressGuardedHttp.BlockedAddressException) {
                // Refused before connecting. No address is named; "refused" keeps it an unavailable server.
                return "the connection to the MCP server was refused: its host name resolves to a private or "
                        + "reserved network address";
            }
            if (t instanceof FailFastSseClientTransport.StreamClosed) {
                // A legacy SSE server ended the event stream its answers come back on.
                return "the MCP server closed its event stream";
            }
            if (t instanceof io.modelcontextprotocol.spec.McpTransportException
                    && t.getMessage() != null && t.getMessage().toLowerCase(Locale.ROOT).contains("stream closed")) {
                // Since SDK 2.1.0 the legacy SSE transport ends the session itself when the stream closes
                // before its first event, before StreamClosed is seen. The text is only matched, never shown.
                return "the MCP server closed its event stream";
            }
            if (t instanceof UnknownHostException) {
                return "the MCP server's host name could not be resolved";
            }
            if (t instanceof ConnectException || t instanceof NoRouteToHostException) {
                return "the connection to the MCP server was refused";
            }
            if (t instanceof SocketTimeoutException || t instanceof HttpTimeoutException
                    || t instanceof TimeoutException) {
                return "the MCP server did not answer in time";
            }
            if (t instanceof SSLException || t instanceof CertPathBuilderException
                    || t instanceof CertificateException) {
                return "the TLS connection to the MCP server failed, for example because its "
                        + "certificate is not trusted";
            }
            if (t instanceof JsonProcessingException || t instanceof HttpMessageNotReadableException) {
                return "the MCP server's answer could not be read";
            }
        }
        // The MCP SDK reports a failed handshake, including a protocol revision it does not
        // implement, as "Client failed to initialize ...". The text is only matched, never shown.
        seen.clear();
        depth = 0;
        for (Throwable t = failure; t != null && depth < MAX_CAUSES && seen.add(t); t = t.getCause(), depth++) {
            String message = t.getMessage();
            if (message != null && message.toLowerCase(Locale.ROOT).contains("failed to initialize")) {
                return "the MCP session could not start; the server may use a protocol revision "
                        + "this gateway does not support";
            }
        }
        return "the MCP server could not be reached, or its answer could not be read";
    }
}
