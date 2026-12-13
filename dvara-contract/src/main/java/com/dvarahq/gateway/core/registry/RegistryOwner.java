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

/**
 * Who looks after an MCP server or an A2A agent entry, and how to reach them.
 *
 * <p>{@code workspace_id} says who may use an entry; it does not say who owns it. The owner is free text — a person
 * or a team — rather than a link to a user, so an owner who leaves does not take the record with them. The contact
 * is free text too: an email address, a chat channel or an on-call rota. Both are optional.
 *
 * <p>The control plane's forms and a GitOps import apply the same rules, so every write path stores the same thing.
 */
public final class RegistryOwner {

    /** The column width in {@code mcp_servers} and {@code a2a_agents} (V53). */
    public static final int MAX_LENGTH = 255;

    private RegistryOwner() {
    }

    /** The value to store: trimmed, and {@code null} when blank. */
    public static String normalize(String value) {
        if (value == null) {
            return null;
        }
        String t = value.trim();
        return t.isEmpty() ? null : t;
    }

    /**
     * Why a value cannot be stored, or {@code null} when it can. {@code label} names the field in the message, such
     * as "Owner" or "Owner contact".
     */
    public static String reject(String value, String label) {
        String v = normalize(value);
        if (v != null && v.length() > MAX_LENGTH) {
            return label + " is " + v.length() + " characters long. The limit is " + MAX_LENGTH + ".";
        }
        return null;
    }

    /**
     * Whether an entry with this owner passes an owner filter: a case-insensitive substring match. A blank filter
     * passes every entry, including one with no owner; a non-blank filter never matches an entry with no owner.
     */
    public static boolean matches(String owner, String filter) {
        String f = normalize(filter);
        if (f == null) {
            return true;
        }
        return owner != null && owner.toLowerCase(java.util.Locale.ROOT).contains(f.toLowerCase(java.util.Locale.ROOT));
    }
}
