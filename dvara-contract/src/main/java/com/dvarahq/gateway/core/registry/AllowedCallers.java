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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Who may use an A2A agent or an MCP server (contract C4): groups, users, calling agents and API keys.
 *
 * <p>Empty (or absent) keeps today's rule: anyone the workspace's keys and policies allow. Not empty: only a caller
 * that matches ONE of the lists. {@code groups} match the verified user token's groups; {@code users} the user's
 * email (case-insensitive) or control plane user id; {@code agents} the calling agent; {@code apiKeys} the calling key's
 * id. The gateway checks it on every A2A doorway and on MCP tools/list and tools/call; the control plane checks it again
 * when it exchanges a token for an agent (C5).
 *
 * @param groups  group names, matched exactly
 * @param users   emails or control plane user ids
 * @param agents  calling agent ids
 * @param apiKeys API key ids
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record AllowedCallers(List<String> groups, List<String> users, List<String> agents, List<String> apiKeys) {

    /** The most entries one list keeps. */
    public static final int MAX_ENTRIES = 200;

    /** The longest entry. */
    public static final int MAX_LENGTH = 255;

    public AllowedCallers {
        groups = clean(groups);
        users = clean(users);
        agents = clean(agents);
        apiKeys = clean(apiKeys);
    }

    /** No list: anyone the keys and policies allow. */
    public static final AllowedCallers NONE = new AllowedCallers(null, null, null, null);

    /** Whether every list is empty, which is no restriction. */
    @JsonIgnore
    public boolean isEmpty() {
        return groups.isEmpty() && users.isEmpty() && agents.isEmpty() && apiKeys.isEmpty();
    }

    /** Whether {@code allowed} restricts anything: null and empty do not. */
    public static boolean restricts(AllowedCallers allowed) {
        return allowed != null && !allowed.isEmpty();
    }

    /** Who is calling, as far as the gateway or the control plane verified it. Any part may be null or empty. */
    public record Caller(String userId, String email, List<String> groups, String agentId, String apiKeyId) {
        public Caller {
            groups = groups == null ? List.of() : List.copyOf(groups);
        }
    }

    /**
     * Which list admitted {@code caller}: {@code groups}, {@code users}, {@code agents} or {@code apiKeys}; {@code any}
     * when nothing is restricted; null when the caller is not allowed.
     */
    public static String admittedBy(AllowedCallers allowed, Caller caller) {
        if (!restricts(allowed)) {
            return "any";
        }
        if (caller == null) {
            return null;
        }
        for (String g : caller.groups()) {
            if (allowed.groups.contains(g)) {
                return "groups";
            }
        }
        for (String u : allowed.users) {
            if ((caller.email() != null && u.equalsIgnoreCase(caller.email().trim()))
                    || (caller.userId() != null && u.equals(caller.userId()))) {
                return "users";
            }
        }
        if (caller.agentId() != null && allowed.agents.contains(caller.agentId())) {
            return "agents";
        }
        if (caller.apiKeyId() != null && allowed.apiKeys.contains(caller.apiKeyId())) {
            return "apiKeys";
        }
        return null;
    }

    /** Why the lists cannot be saved, or null: too many entries, or one too long. */
    public static String reject(AllowedCallers allowed) {
        if (allowed == null) {
            return null;
        }
        for (Map.Entry<String, List<String>> e : Map.of("groups", allowed.groups, "users", allowed.users,
                "agents", allowed.agents, "apiKeys", allowed.apiKeys).entrySet()) {
            if (e.getValue().size() > MAX_ENTRIES) {
                return "allowedUsers." + e.getKey() + " has more than " + MAX_ENTRIES + " entries.";
            }
            for (String v : e.getValue()) {
                if (v.length() > MAX_LENGTH) {
                    return "An entry in allowedUsers." + e.getKey() + " is longer than " + MAX_LENGTH
                            + " characters.";
                }
            }
        }
        return null;
    }

    /** The lists from four comma- or line-separated texts, as a page form sends them; null when all are empty. */
    public static AllowedCallers fromText(String groups, String users, String agents, String apiKeys) {
        AllowedCallers a = new AllowedCallers(split(groups), split(users), split(agents), split(apiKeys));
        return a.isEmpty() ? null : a;
    }

    /** A list as one comma-separated text, for a form field. */
    public static String text(List<String> values) {
        return values == null ? "" : String.join(", ", values);
    }

    /** What an audit record says about the lists: how many entries each holds, never the entries. */
    @JsonIgnore
    public Map<String, Object> summary() {
        return Map.of("groups", groups.size(), "users", users.size(), "agents", agents.size(),
                "api_keys", apiKeys.size());
    }

    private static List<String> split(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        return List.of(text.split("[,\\n\\r]+"));
    }

    private static List<String> clean(Collection<String> values) {
        if (values == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String v : new LinkedHashSet<>(values.stream().filter(Objects::nonNull).map(String::trim)
                .filter(s -> !s.isEmpty()).toList())) {
            out.add(v);
        }
        return List.copyOf(out);
    }

}
