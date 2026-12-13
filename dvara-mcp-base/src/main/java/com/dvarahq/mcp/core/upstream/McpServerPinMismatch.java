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

import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerPins;
import com.dvarahq.gateway.core.mcp.McpStdioFingerprint;

/**
 * A server is not what it is pinned to: its STDIO command no longer runs the pinned file, package
 * or image, or its TLS key is not the pinned one. Nothing was sent to it: a STDIO process was not started, and an HTTP
 * connection was closed in the TLS handshake, before the request.
 */
public final class McpServerPinMismatch extends RuntimeException {

    /** The error code a refused call answers with. */
    public static final String ERROR_CODE = "mcp_server_pin_mismatch";

    /** {@code stdio} or {@code tls_key}. */
    private final String pin;
    private final String serverId;
    private final String pinned;
    private final McpServerPins found;

    private McpServerPinMismatch(String pin, String serverId, String pinned, McpServerPins found, String message) {
        super(message);
        this.pin = pin;
        this.serverId = serverId;
        this.pinned = pinned;
        this.found = found;
    }

    /** What a STDIO start found instead of the pinned fingerprint; {@code found} is null when nothing could be read. */
    static McpServerPinMismatch stdio(McpServer server, McpStdioFingerprint pinned, McpStdioFingerprint found,
                                      String unreadable) {
        McpServerPins held = McpServerPins.builder().stdio(found).stdioUnpinned(found == null ? unreadable : null)
                .build();
        return new McpServerPinMismatch("stdio", server.getServerId(), pinned.toString(), held,
                "MCP server '" + server.getServerId() + "' was not started: its command no longer runs what it is "
                        + "pinned to (pinned " + pinned + ", found "
                        + (found != null ? found.toString() : unreadable) + ")");
    }

    /** What a connection's TLS key was instead of the pinned one. */
    static McpServerPinMismatch tlsKey(McpServer server, String pinned, String found) {
        return new McpServerPinMismatch("tls_key", server.getServerId(), pinned,
                McpServerPins.builder().tlsKeySha256(found).build(),
                "MCP server '" + server.getServerId() + "' was not called: its TLS key is not the pinned one "
                        + "(pinned sha256/" + pinned + ", found sha256/" + found + ")");
    }

    /** The mismatch behind a failure, or null. */
    /**
     * A mismatch a gateway reported for a sync it ran: the control plane holds it as it holds one it met
     * itself.
     */
    public static McpServerPinMismatch reported(String pin, String serverId, String pinned, McpServerPins found,
                                                String message) {
        return new McpServerPinMismatch(pin, serverId, pinned, found == null ? new McpServerPins() : found, message);
    }

    public static McpServerPinMismatch find(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof McpServerPinMismatch mismatch) {
                return mismatch;
            }
        }
        return null;
    }

    public String pin() {
        return pin;
    }

    public String serverId() {
        return serverId;
    }

    /** The pin, as a log line shows it. */
    public String pinned() {
        return pinned;
    }

    /** What was found, as pins: the value to hold for approval. */
    public McpServerPins found() {
        return found;
    }

    /** What was found, as a log line shows it. */
    public String foundText() {
        if (found.getTlsKeySha256() != null) {
            return found.getTlsKeySha256();
        }
        return found.getStdio() != null ? found.getStdio().toString() : found.getStdioUnpinned();
    }
}
