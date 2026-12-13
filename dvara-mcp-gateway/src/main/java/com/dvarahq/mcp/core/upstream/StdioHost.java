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

import com.dvarahq.gateway.core.plane.ControlPlaneRole;

/**
 * Whether this process may start a STDIO MCP server.
 *
 * <p>A STDIO server is a third-party program: often a package fetched from npm or PyPI at start. It runs as the
 * process that starts it, with that process's files and network. The control plane holds the database password and the
 * encryption master password, so it is the worst place to run one. Only a gateway starts STDIO servers. The control plane
 * never does, for a tool sync or for anything else.</p>
 *
 * <p>The answer comes from the control-plane marker that only the control plane image ships
 * ({@link ControlPlaneRole}). No property or environment variable can change it, so no setting can turn STDIO back on
 * inside the control plane. Every STDIO start checks it twice: the connector before it reads the pin, and the transport before
 * it builds the process.</p>
 */
public final class StdioHost {

    /** What a person is told when a STDIO server's tools are asked for on the control plane. */
    public static final String REFUSAL = "The control plane does not start STDIO MCP servers. A STDIO server runs only on a "
            + "gateway, so the control plane cannot sync its tools. Put the server's tool list in the GitOps import "
            + "(mcp_servers[].toolCatalog) instead.";

    private StdioHost() {
    }

    /** True on a gateway; false on the control plane. */
    public static boolean startsStdio() {
        return !ControlPlaneRole.isControlPlane();
    }

    /**
     * Refuses a STDIO start on the control plane.
     *
     * @param serverId the server that would have started, for the message
     * @throws StdioRefused on the control plane; nothing has started
     */
    public static void check(String serverId) {
        if (!startsStdio()) {
            throw new StdioRefused(serverId);
        }
    }

    /** A STDIO start refused because this process is the control plane. Nothing was started. */
    public static final class StdioRefused extends IllegalStateException {
        StdioRefused(String serverId) {
            super(REFUSAL + (serverId != null ? " (MCP server '" + serverId + "')" : ""));
        }

        /** The refusal behind a failure, or null. */
        public static StdioRefused find(Throwable failure) {
            int depth = 0;
            for (Throwable t = failure; t != null && depth < 16; t = t.getCause(), depth++) {
                if (t instanceof StdioRefused refused) {
                    return refused;
                }
            }
            return null;
        }
    }
}
