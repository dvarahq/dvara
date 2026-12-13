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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * What a registered MCP server or A2A agent says about itself, for the discovery endpoints. Display only:
 * nothing here is enforced, and nothing here is a secret or an upstream address.
 *
 * <p>The control plane fills it from what it already stores: for an MCP server the {@code serverInfo} it pinned
 * ({@code pinned_identity}); for an A2A agent the cached Agent Card's name, description, version and skill ids, and
 * the card's trust state. The config bundle carries it as {@code dl}, only when there is something in it, so the
 * gateway can answer without a database or a fetch.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class RegistryListing {

    /** The longest text kept in a listing field; the upstream chooses these. */
    public static final int MAX_TEXT = 500;

    /** The most capability tokens kept (skill or tool ids). */
    public static final int MAX_CAPABILITIES = 200;

    /** The name the server or agent reports (MCP {@code serverInfo.name}, Agent Card {@code name}). */
    private String name;

    /** The Agent Card's description. MCP {@code serverInfo} carries none here. */
    private String description;

    /** The version the server or agent reports (MCP {@code serverInfo.version}, Agent Card {@code version}). */
    private String version;

    /** Skill ids from the Agent Card. Tool names are not repeated here: the bundle already carries the tool catalog. */
    private List<String> capabilities;

    /** The Agent Card's trust state ({@code VERIFIED}, {@code SELF_SIGNED}, {@code UNSIGNED}, {@code INVALID}). */
    private String trustState;

    /** Whether there is nothing to carry. */
    public boolean isEmpty() {
        return blank(name) && blank(description) && blank(version) && blank(trustState)
                && (capabilities == null || capabilities.isEmpty());
    }

    /** {@code value} stripped and cut to {@link #MAX_TEXT}; null when blank. */
    public static String text(Object value) {
        if (!(value instanceof String s) || s.isBlank()) {
            return null;
        }
        String t = s.strip();
        return t.length() <= MAX_TEXT ? t : t.substring(0, MAX_TEXT);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
