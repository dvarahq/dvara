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
package com.dvarahq.gateway.core.mcp.signin;

import java.time.Instant;

/**
 * The MCP sign-in settings: kept by the control plane, read on a gateway from the config bundle. Every save raises the
 * version, so two admins editing at once cannot overwrite each other.
 */
public interface McpSignInSettingsRepository {

    /** The settings now and their version; version 0 and {@link McpSignInSettings#NONE} before any save. */
    record Current(McpSignInSettings settings, long version, String updatedBy, Instant updatedAt) {
    }

    /** Raised when the settings were saved by someone else since {@code expectedVersion} was read. */
    class StaleVersionException extends IllegalStateException {
        public StaleVersionException(long expected, long actual) {
            super("The MCP sign-in settings changed since you opened them (version " + expected + ", now " + actual
                    + "). Reload and make your change again.");
        }
    }

    McpSignInSettingsRepository NONE = new McpSignInSettingsRepository() {
        @Override
        public Current current() {
            return new Current(McpSignInSettings.NONE, 0, null, null);
        }

        @Override
        public long save(McpSignInSettings settings, String actor, long expectedVersion) {
            throw new UnsupportedOperationException("MCP sign-in settings are not managed on this process");
        }
    };

    Current current();

    /**
     * Stores {@code settings} as the next version, if the current version is still {@code expectedVersion}.
     *
     * @return the new version
     * @throws StaleVersionException when it is not
     */
    long save(McpSignInSettings settings, String actor, long expectedVersion);
}
