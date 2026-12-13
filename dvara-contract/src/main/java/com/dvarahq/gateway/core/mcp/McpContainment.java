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
package com.dvarahq.gateway.core.mcp;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Arrays;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * How an MCP server is contained, as the owner declared it.
 *
 * <p><b>Declared, not verified.</b> The gateway cannot see inside a container or a sandbox. It carries what the owner
 * told it: on the server page, in the config bundle and on every tool call's audit record, so an auditor can see what
 * was claimed for the server that ran a call.
 *
 * <p><b>A STDIO server is a gateway child.</b> The gateway starts it as its own child process, so it can claim nothing
 * else. {@link #effective} returns {@link #GATEWAY_CHILD} for it whatever is stored, and the control plane refuses any other
 * value for one.
 *
 * <p>The wire form is lower case with a hyphen ({@code gateway-child}): in the server form, a GitOps file, the
 * bundle and the audit record.
 */
public enum McpContainment {

    /** Nothing declared. The default for a server that is not STDIO. */
    NONE("none"),

    /** A child process of the gateway: a STDIO server, and only one. */
    GATEWAY_CHILD("gateway-child"),

    /** Runs in a container the customer runs. */
    CONTAINER("container"),

    /** Runs in a sandbox (gVisor, Kata, a microVM and the like) the customer runs. */
    SANDBOXED("sandboxed"),

    /** A remote service run by someone else. */
    REMOTE("remote");

    private final String wire;

    McpContainment(String wire) {
        this.wire = wire;
    }

    /** The lower-case, hyphenated name used everywhere outside Java. */
    @JsonValue
    public String wire() {
        return wire;
    }

    /** Every wire name, comma-separated, for a message. */
    public static String allowed() {
        return Arrays.stream(values()).map(McpContainment::wire).collect(Collectors.joining(", "));
    }

    /**
     * The value for a wire name or a constant name, ignoring case and surrounding space. Null or blank is null (not
     * set). Anything else is refused, naming the values allowed.
     */
    @JsonCreator
    public static McpContainment parse(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        McpContainment found = lenient(value);
        if (found == null) {
            throw new IllegalArgumentException("Containment '" + value.trim() + "' is not one of: " + allowed() + ".");
        }
        return found;
    }

    /** As {@link #parse}, but a value this build does not know is null rather than an error. For the bundle. */
    public static McpContainment lenient(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String v = value.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        for (McpContainment c : values()) {
            if (c.wire.equals(v)) {
                return c;
            }
        }
        return null;
    }

    /** A STDIO server can only be {@link #GATEWAY_CHILD}. */
    public static boolean allowedFor(McpTransport transport, McpContainment containment) {
        return transport != McpTransport.STDIO || containment == null || containment == GATEWAY_CHILD;
    }

    /** Why a value is refused for this transport, or null when it is allowed. */
    public static String problem(McpTransport transport, McpContainment containment) {
        return allowedFor(transport, containment) ? null
                : "A STDIO server runs as a child process of the gateway, so its containment can only be "
                        + GATEWAY_CHILD.wire + ", not " + containment.wire + ".";
    }

    /**
     * The containment that applies to a server: {@link #GATEWAY_CHILD} for a STDIO server always; otherwise what was
     * declared, or {@link #NONE} when nothing was.
     */
    public static McpContainment effective(McpTransport transport, McpContainment declared) {
        if (transport == McpTransport.STDIO) {
            return GATEWAY_CHILD;
        }
        return declared == null ? NONE : declared;
    }

    /** {@link #effective(McpTransport, McpContainment)} for a server; null for no server. */
    public static McpContainment effective(McpServer server) {
        return server == null ? null : effective(server.getTransport(), server.getContainment());
    }
}
