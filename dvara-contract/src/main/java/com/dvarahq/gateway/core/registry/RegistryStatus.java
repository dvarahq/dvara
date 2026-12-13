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
package com.dvarahq.gateway.core.registry;

import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.mcp.McpServerStatus;

import java.util.Locale;

/**
 * The one lifecycle vocabulary for registry entries: the MCP Registry's {@code active}, {@code deprecated} and
 * {@code deleted}.
 *
 * <p>The catalog stores it ({@code catalog_entries.status}). A registered MCP server or A2A agent keeps its own,
 * finer status ({@link McpServerStatus}, {@link A2aAgentStatus}), because the gateway enforces that one; {@link #of}
 * says what each means in this vocabulary. Only {@code ACTIVE} can be called, so only {@link #ACTIVE} entries are
 * listed by the discovery endpoints.
 */
public enum RegistryStatus {
    /** Listed and usable. */
    ACTIVE,
    /** Still known, not to be used: a suspended, disabled or quarantined server or agent, or a deprecated listing. */
    DEPRECATED,
    /** Gone from the source. Kept only where a source still reports it. */
    DELETED;

    /** The lower-case name the MCP Registry API uses ({@code active}, {@code deprecated}, {@code deleted}). */
    public String wireName() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** A registered MCP server's status in this vocabulary: ACTIVE is active, anything else deprecated. */
    public static RegistryStatus of(McpServerStatus status) {
        return status == McpServerStatus.ACTIVE ? ACTIVE : DEPRECATED;
    }

    /** A registered A2A agent's status in this vocabulary: ACTIVE is active, anything else deprecated. */
    public static RegistryStatus of(A2aAgentStatus status) {
        return status == A2aAgentStatus.ACTIVE ? ACTIVE : DEPRECATED;
    }

    /**
     * A status a source reported ({@code active}, {@code deprecated}, {@code deleted}, any case); {@link #ACTIVE} for
     * null, blank or a word this release does not know, which is what a listing without a status means.
     */
    public static RegistryStatus fromWire(String value) {
        if (value == null || value.isBlank()) {
            return ACTIVE;
        }
        try {
            return valueOf(value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return ACTIVE;
        }
    }
}
