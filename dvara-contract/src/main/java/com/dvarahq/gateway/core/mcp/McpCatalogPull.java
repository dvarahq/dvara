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
 * The seam a tool sync asks about a server's {@code credentialRef} that may name a catalog pull's token: a
 * token the control plane signs for an MCPRun catalog pull when it runs, not a stored credential. The paid build
 * supplies the rules and the signer ({@code McpCatalogPullToken}); the open default, {@link #NONE}, names no such
 * reference, so every {@code credentialRef} is an ordinary stored credential.
 */
public interface McpCatalogPull {

    /** No catalog pull: no reference is reserved. */
    McpCatalogPull NONE = new McpCatalogPull() {
        @Override
        public boolean names(String credentialRef) {
            return false;
        }

        @Override
        public String token(McpServer server, String supplied) {
            throw new IllegalStateException("this gateway signs no catalog pull token");
        }
    };

    /** Whether {@code credentialRef} names a catalog pull's token rather than a stored credential. */
    boolean names(String credentialRef);

    /**
     * The token to send for {@code server}, a record whose {@code credentialRef} {@link #names} the reference.
     *
     * @param supplied a token already signed for this sync (a gateway job carries one); null or blank when none
     * @throws IllegalStateException when the record may not use the reference, or no token can be signed here; the
     *                               message says why in plain words
     */
    String token(McpServer server, String supplied);
}
