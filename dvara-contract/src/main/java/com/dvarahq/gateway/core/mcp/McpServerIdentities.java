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
 * Approving a held change of server identity. The sync that sees a new {@code serverInfo} keeps the pinned one
 * and holds the new one as {@link McpServer#getPendingIdentity()}; approving moves it into the pin.
 */
public final class McpServerIdentities {

    private McpServerIdentities() {
    }

    /** Whether a server has a changed identity waiting for approval. */
    public static boolean pending(McpServer server) {
        return server != null && server.getPendingIdentity() != null;
    }

    /**
     * Approves a held identity: it becomes the pinned one.
     *
     * @return the identity approved, or null when nothing was held
     */
    public static McpServerIdentity approvePending(McpServer server) {
        if (!pending(server)) {
            return null;
        }
        McpServerIdentity approved = server.getPendingIdentity();
        server.setPinnedIdentity(approved);
        server.setPendingIdentity(null);
        return approved;
    }
}
