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

import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * The operator's switch for STDIO MCP servers on the gateway: {@value #PROPERTY}, environment variable
 * {@value #ENV}.
 *
 * <p>A STDIO server is a third-party program that the gateway starts as its own child process, with no sandbox. A
 * hardened install that wants no third-party code in the gateway pod turns the switch off. Then the gateway starts no
 * STDIO process at all: a call to a STDIO server is refused 403 {@value #CODE} and audited as a DENY, and a tool list,
 * a health probe or a tool sync of one fails without starting anything. HTTP servers are not affected.</p>
 *
 * <p>The switch is on by default, so no install breaks. While it is on the gateway logs one WARN at startup. The
 * owner decides when the default flips; that is a separate, announced change.</p>
 *
 * <p>This is not {@link StdioHost}. That one is a marker no setting can change, and it keeps STDIO off the control plane.
 * This one is a setting, and it is read on a gateway.</p>
 */
public final class StdioSwitch {

    private static final Logger log = LoggerFactory.getLogger(StdioSwitch.class);

    public static final String PROPERTY = "dvara.mcp.stdio.enabled";
    public static final String ENV = "DVARA_MCP_STDIO_ENABLED";

    /** The code a refused call is answered with. */
    public static final String CODE = "mcp_stdio_disabled";

    /** The code a refused tool sync fails with. */
    public static final String SYNC_CODE = "MCP_STDIO_DISABLED";

    /** The startup WARN while the switch is on. */
    static final String WARN_ON = "STDIO MCP servers run inside the gateway with no sandbox. Each one is a third-party "
            + "program started as a child process of the gateway, with its files and network. Set " + PROPERTY
            + "=false (" + ENV + "=false) to refuse them.";

    /** The startup line while the switch is off. */
    static final String INFO_OFF = "STDIO MCP servers are off (" + PROPERTY + "=false): the gateway starts no STDIO "
            + "server and refuses a call to one with " + CODE + ".";

    private StdioSwitch() {
    }

    /** Whether the server is one this switch covers: a STDIO server. */
    public static boolean covers(McpServer server) {
        return server != null && EffectiveMcpTransport.of(server.getTransport()) == McpTransport.STDIO;
    }

    /** The sentence a refusal carries. */
    public static String message(String serverId) {
        return "MCP server '" + serverId + "' was not called: it is a STDIO server, and STDIO MCP servers are "
                + "turned off on this gateway (" + PROPERTY + "=false). No process was started. Register the server "
                + "over HTTP (transport=STREAMABLE_HTTP), or turn the switch on.";
    }

    /** The answer to a call refused because the switch is off. Nothing was started. */
    public static McpResponse refusal(McpServer server) {
        String message = message(server != null ? server.getServerId() : null);
        return McpResponse.builder()
                .httpStatus(403)
                .body(Map.of("error", Map.of("message", message, "type", "mcp_error", "code", CODE)))
                .latencyMs(0)
                .responseBytes(0)
                .errorCode(CODE)
                .errorMessage(message)
                .build();
    }

    /**
     * Logs the switch once, at startup, on a gateway: a WARN while it is on, one INFO line while it is off. The control plane
     * starts no STDIO server whatever the switch says ({@link StdioHost}), so there it logs nothing.
     */
    public static void logAtStartup(boolean enabled) {
        if (!StdioHost.startsStdio()) {
            return;
        }
        if (enabled) {
            log.warn(WARN_ON);
        } else {
            log.info(INFO_OFF);
        }
    }

    /** A STDIO start refused because the switch is off. Nothing was started. */
    public static final class StdioDisabled extends IllegalStateException {
        StdioDisabled(String serverId) {
            super(message(serverId));
        }

        /** The refusal behind a failure, or null. */
        public static StdioDisabled find(Throwable failure) {
            int depth = 0;
            for (Throwable t = failure; t != null && depth < 16; t = t.getCause(), depth++) {
                if (t instanceof StdioDisabled disabled) {
                    return disabled;
                }
            }
            return null;
        }
    }
}
