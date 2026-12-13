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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Objects;

/**
 * What an MCP server says it is: the {@code name} and {@code version} of the {@code serverInfo} it reports in
 * its {@code initialize} result, or in its {@code server/discover} result on 2026-07-28.
 *
 * <p>This is the server's own claim. A server that lies about its version passes. It is still the one statement of
 * identity every MCP server makes, so it is pinned at the first sync and a change is held for approval, the way tool pinning
 * holds a changed tool definition ({@link McpServerIdentities}).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class McpServerIdentity {

    /** The longest name or version kept: the server chooses both. */
    public static final int MAX_LENGTH = 200;

    private String name;
    private String version;

    /** An identity from what a server reported, cut to {@link #MAX_LENGTH}; null when it reported neither. */
    public static McpServerIdentity of(String name, String version) {
        String n = cut(name);
        String v = cut(version);
        return n == null && v == null ? null : new McpServerIdentity(n, v);
    }

    /** Whether two identities name the same server and version. */
    public boolean sameAs(McpServerIdentity other) {
        return other != null && Objects.equals(name, other.name) && Objects.equals(version, other.version);
    }

    /** {@code name version}, for a log line or a page. */
    @Override
    public String toString() {
        return (name != null ? name : "?") + " " + (version != null ? version : "?");
    }

    private static String cut(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        String t = s.strip();
        return t.length() <= MAX_LENGTH ? t : t.substring(0, MAX_LENGTH);
    }
}
