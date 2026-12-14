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
package com.dvarahq.gateway.core.a2a;

/**
 * How DVARA authenticates to an upstream A2A peer agent (mirrors {@code McpAuthMode}).
 *
 * <ul>
 *   <li>{@link #STORED} — default: DVARA resolves the agent's own stored {@code credentialRef}
 *       and forwards it. One credential for all callers.</li>
 *   <li>{@link #DELEGATED} — on-behalf-of: DVARA forwards the caller-supplied bearer token
 *       (from {@code X-Dvara-Delegated-Authorization}) to the peer so it enforces that end
 *       user's own permissions. Never stored or logged. The agent says how: exchanged at
 *       the peer's token endpoint (RFC 8693), or passed through unchanged by an explicit choice
 *       ({@code delegatedPassthrough}).</li>
 * </ul>
 */
public enum A2aAuthMode {

    STORED,
    DELEGATED;

    /** Case-insensitive parse; null / unknown → {@link #STORED} (the safe default). */
    public static A2aAuthMode fromString(String value) {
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