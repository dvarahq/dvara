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

import java.util.Map;

/**
 * What happens to a server that is not what it is pinned to, beyond refusing it.
 *
 * <p>{@link #NONE} is the default: nothing is held and the server is not quarantined. The call is refused and the
 * operator re-pins the server in {@code gateway.yaml}. A build with an approval flow supplies an implementation that
 * holds what was found, quarantines the server and lets someone approve the change.
 */
public interface McpServerQuarantine {

    /** Holds nothing and quarantines nothing: a mismatch is only refused. */
    McpServerQuarantine NONE = new McpServerQuarantine() {
        @Override
        public boolean hold(McpServer server, McpServerPins found) {
            return false;
        }

        @Override
        public boolean pending(McpServer server) {
            return false;
        }

        @Override
        public Map<String, Object> approvePending(McpServer server) {
            return Map.of();
        }
    };

    /**
     * Holds what a start or a connection found instead of the pin. The pin is kept.
     *
     * @param found what was found: its STDIO fingerprint (or why none could be read), or its TLS key
     * @return true when this is a new hold; false when nothing is held or the same was already held
     */
    boolean hold(McpServer server, McpServerPins found);

    /** Whether the server has a held pin mismatch waiting for approval. */
    boolean pending(McpServer server);

    /**
     * Approves a held mismatch: what was found becomes the pin.
     *
     * @return what was approved, for the audit record; empty when nothing was held
     */
    Map<String, Object> approvePending(McpServer server);

    /** Whether this holds and quarantines, as opposed to {@link #NONE}. */
    default boolean quarantines() {
        return this != NONE;
    }
}
