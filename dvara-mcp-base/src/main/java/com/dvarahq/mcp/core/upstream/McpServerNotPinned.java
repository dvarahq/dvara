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

/**
 * A gateway refused to start a STDIO MCP server whose command runs a script or an executable, because no pin is
 * held for that command yet. Such a pin is the hash of a file on the host that runs the command, so the control plane does
 * not take it: the first gateway that syncs the server takes it, and the control plane adopts it. Until then nothing starts,
 * so no command runs unchecked. Nothing was started.
 *
 * <p>This is not a {@link McpServerPinMismatch}: nothing differs from a pin, there is no pin yet. The server is not
 * quarantined; a tool sync on a gateway takes the pin, and the server then starts.
 */
public final class McpServerNotPinned extends IllegalStateException {

    /** The error code a refused call answers with. */
    public static final String ERROR_CODE = "mcp_server_not_pinned";

    private final String serverId;
    private final String command;
    private final String reason;

    private McpServerNotPinned(String serverId, String command, String reason) {
        super(message(serverId, reason));
        this.serverId = serverId;
        this.command = command;
        this.reason = reason;
    }

    /**
     * The refusal for {@code server}.
     *
     * @param reason why no pin is held, as recorded on the server ({@code stdioUnpinned}); null when none is recorded
     */
    public static McpServerNotPinned of(McpServer server, String reason) {
        return new McpServerNotPinned(server.getServerId(), server.getCommand(), reason);
    }

    /** The sentence a refusal carries, for the log, the caller and a failed sync. */
    public static String message(String serverId, String reason) {
        return "MCP server '" + serverId + "' was not started: its command runs a script or an executable, which is "
                + "pinned by the hash of a file on the gateway's host, and no pin is held for it yet"
                + (reason != null && !reason.isBlank() && !StdioFingerprints.awaitsGateway(reason)
                        ? " (" + reason + ")" : "")
                + ". Run Sync Tools for the server: the gateway that syncs it takes the pin, and the server then "
                + "starts.";
    }

    /** The refusal behind a failure, or null. */
    public static McpServerNotPinned find(Throwable failure) {
        int depth = 0;
        for (Throwable t = failure; t != null && depth < 16; t = t.getCause(), depth++) {
            if (t instanceof McpServerNotPinned refused) {
                return refused;
            }
        }
        return null;
    }

    public String serverId() {
        return serverId;
    }

    public String command() {
        return command;
    }

    /** Why no pin is held, as recorded on the server; may be null. */
    public String reason() {
        return reason;
    }
}
