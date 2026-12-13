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

/**
 * How DVARA authenticates to an upstream MCP server.
 *
 * <ul>
 *   <li>{@link #STORED} — the default: DVARA resolves the server's own stored {@code credentialRef}
 *       (vault / env / DB secret) and forwards it. One credential for all callers.</li>
 *   <li>{@link #DELEGATED} — on-behalf-of: DVARA forwards the <em>caller-supplied</em> bearer token
 *       (from the {@code X-Dvara-Delegated-Authorization} request header) to the upstream instead of the
 *       stored credential, so the upstream enforces that end user's own permissions (e.g. a user's own
 *       GitHub). The token is never stored or logged — audit records only {@code auth_mode=delegated}
 *       and a fingerprint. The server says how: the caller's token is exchanged
 *       at a token endpoint for one scoped to the server (RFC 8693, {@code upstreamAuth.oauth} with the
 *       {@code TOKEN_EXCHANGE} grant), or passed through unchanged by the operator's explicit choice
 *       ({@code delegatedPassthrough}).</li>
 * </ul>
 */
public enum McpAuthMode {

    STORED,
    DELEGATED;

    /** Case-insensitive parse; null / unknown → {@link #STORED} (the safe, back-compatible default). */
    public static McpAuthMode fromString(String value) {
        if (value == null) {
            return STORED;
        }
        try {
            return valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return STORED;
        }
    }
}