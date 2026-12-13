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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * What an MCP server is pinned to beyond the identity it reports (OWASP MCP04).
 *
 * <p>Used twice on a server: {@link McpServer#getPins()} holds the approved pins, which gateways check;
 * {@link McpServer#getPendingPins()} holds what a start or a connection found instead, until it is approved the way a
 * changed tool definition is.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class McpServerPins {

    /** A STDIO server: what its command runs. Null when nothing could be pinned, or it is not a STDIO server. */
    private McpStdioFingerprint stdio;

    /**
     * A STDIO server that could not be pinned: why ({@code npx} with no exact version, an image named by a tag, a
     * command not found). Shown as a warning; nothing is checked. Null when it is pinned.
     */
    private String stdioUnpinned;

    /**
     * An HTTP server: the SHA-256 of the TLS public key (the certificate's SubjectPublicKeyInfo) it must present, in
     * standard base64. Set by a person, never learned. Null checks nothing beyond normal certificate validation.
     */
    private String tlsKeySha256;

    /** Whether nothing is set. */
    @JsonIgnore
    public boolean isEmpty() {
        return stdio == null && stdioUnpinned == null && tlsKeySha256 == null;
    }
}
