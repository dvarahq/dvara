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
package com.dvarahq.mcp.core.file;

import com.dvarahq.gateway.core.mcp.signin.McpSignInSettings;
import com.dvarahq.gateway.core.mcp.signin.McpSignInSettingsRepository;

/**
 * The MCP sign-in settings of a gateway that runs alone, from {@code gateway.yaml}'s {@code mcp.sign_in}. The file is
 * the only place to change them: a save is refused.
 */
public class FileMcpSignInSettingsRepository implements McpSignInSettingsRepository {

    private volatile Current current;

    public FileMcpSignInSettingsRepository(McpSignInSettings settings) {
        this.current = new Current(settings == null ? McpSignInSettings.NONE : settings, 1, "gateway.yaml", null);
    }

    @Override
    public Current current() {
        return current;
    }

    /** Takes the settings the file now declares. */
    public synchronized void replace(McpSignInSettings settings) {
        current = new Current(settings == null ? McpSignInSettings.NONE : settings, current.version() + 1,
                "gateway.yaml", java.time.Instant.now());
    }

    @Override
    public long save(McpSignInSettings settings, String actor, long expectedVersion) {
        throw new UnsupportedOperationException("This gateway reads the MCP sign-in settings from gateway.yaml; "
                + "change them there and restart");
    }
}
