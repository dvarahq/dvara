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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Finds tool risk hints that contradict what the tool plainly does.
 *
 * <p>A server's hints are claims, and a claim can be wrong. Public catalogues ship delete tools marked
 * {@code readOnlyHint: true, destructiveHint: false}, set by a framework default nobody looked at. A client that
 * trusts those hints treats "delete all integrations" as a harmless read. This class compares each declared hint with
 * the tool's name, description and input schema, and reports a contradiction with its reason.
 *
 * <p>The check is rules, not guesses: three fixed signals, no model, no scoring. A flag must be one a person can read
 * and agree with at a glance, so each rule needs a clear word, matched whole:
 * <ol>
 *   <li>{@code readOnlyHint: true} on a tool whose action is a write ({@link #WRITE_VERBS}).</li>
 *   <li>{@code destructiveHint: false} on a tool whose action is a delete ({@link #DELETE_VERBS}).</li>
 *   <li>{@code openWorldHint: false} on a tool whose action is crawl, scrape or browse, or that fetches or downloads
 *       a {@code url} or {@code uri} it is given.</li>
 * </ol>
 *
 * <p>The tool's action is the first word of its name that is a known verb, read or write: {@code github_delete_repo}
 * deletes, {@code get_post} reads. A name with no known verb falls back to the first word of the description
 * ({@code "Deletes a user account."}). Only a hint the server declared can contradict anything: an undeclared hint
 * takes the specification's cautious default. There is no rule for {@code idempotentHint}, because no name says
 * whether calling a tool twice is safe.
 *
 * <p>A flag is evidence for review, nothing more. It does not change a hint in force or any decision that reads one.
 */
public final class McpToolAnnotationContradictions {

    /** readOnlyHint is true, but the tool writes. */
    public static final String RULE_READ_ONLY_WRITES = "READ_ONLY_BUT_WRITES";
    /** destructiveHint is false, but the tool deletes. */
    public static final String RULE_NOT_DESTRUCTIVE_DELETES = "NOT_DESTRUCTIVE_BUT_DELETES";
    /** openWorldHint is false, but the tool reaches the web. */
    public static final String RULE_CLOSED_WORLD_FETCHES = "CLOSED_WORLD_BUT_FETCHES";

    /** Verbs that remove or revoke something. Each is also a write. */
    public static final Set<String> DELETE_VERBS = Set.of(
            "delete", "remove", "destroy", "drop", "purge", "erase", "wipe", "truncate", "revoke");

    /** Verbs that change something. A tool whose action is one of these is not read-only. */
    public static final Set<String> WRITE_VERBS = union(DELETE_VERBS, Set.of(
            "create", "add", "insert", "update", "upsert", "set", "reset", "patch", "put", "edit", "modify", "write",
            "save", "upload", "send", "post", "publish", "submit", "rename", "move", "overwrite", "replace"));

    /** Verbs that only read. Known so that a name like {@code get_post} is read as a get, not a post. */
    public static final Set<String> READ_VERBS = Set.of(
            "get", "list", "read", "search", "find", "query", "fetch", "describe", "show", "view", "count", "check",
            "lookup", "retrieve", "return", "browse", "download", "crawl", "scrape", "inspect", "preview", "summarize",
            "analyze", "explain", "validate");

    /** An action that always reaches an open world. */
    private static final Set<String> WEB_VERBS = Set.of("crawl", "scrape", "browse");

    /** An action that reaches an open world when the caller hands it an address. */
    private static final Set<String> ADDRESS_VERBS = Set.of("fetch", "download");

    /** Parameter names that carry an address. */
    private static final Set<String> ADDRESS_PARAMS = Set.of("url", "uri");

    /**
     * One contradiction.
     *
     * @param tool    the tool's name
     * @param hint    the hint that is contradicted, such as {@code readOnlyHint}
     * @param claimed the value the server declared
     * @param rule    which rule fired, one of the {@code RULE_} constants
     * @param reason  a sentence a person can check against the tool
     * @param pending true when the hint is waiting for approval rather than in force
     */
    public record Contradiction(String tool, String hint, boolean claimed, String rule, String reason,
                                boolean pending) {
    }

    private McpToolAnnotationContradictions() {
    }

    /** The contradictions in a catalog, tool by tool: the hints in force, then any waiting for approval. */
    public static List<Contradiction> check(List<McpToolDefinition> catalog) {
        List<Contradiction> found = new ArrayList<>();
        if (catalog != null) {
            for (McpToolDefinition tool : catalog) {
                found.addAll(check(tool));
            }
        }
        return found;
    }

    /** The contradictions of one tool: its hints in force, then any waiting for approval. */
    public static List<Contradiction> check(McpToolDefinition tool) {
        List<Contradiction> found = new ArrayList<>();
        if (tool == null) {
            return found;
        }
        found.addAll(check(tool.getName(), tool.getDescription(), tool.getInputSchema(), tool.getAnnotations(),
                false));
        if (tool.getPendingAnnotations() != null) {
            found.addAll(check(tool.getName(), tool.getDescription(), tool.getInputSchema(),
                    tool.getPendingAnnotations(), true));
        }
        return found;
    }

    /** The contradictions between one set of declared hints and the tool they describe. */
    public static List<Contradiction> check(String name, String description, Map<String, Object> inputSchema,
                                            Map<String, Object> annotations, boolean pending) {
        List<Contradiction> found = new ArrayList<>();
        Map<String, Boolean> declared = McpToolAnnotations.declared(annotations);
        if (declared.isEmpty()) {
            return found;
        }
        Action action = action(name, description);
        if (action == null) {
            return found;
        }
        if (Boolean.TRUE.equals(declared.get(McpToolAnnotations.READ_ONLY)) && WRITE_VERBS.contains(action.verb())) {
            found.add(new Contradiction(name, McpToolAnnotations.READ_ONLY, true, RULE_READ_ONLY_WRITES,
                    "readOnlyHint is true, but " + action.evidence() + " the tool "
                            + (DELETE_VERBS.contains(action.verb()) ? "deletes" : "changes") + " something",
                    pending));
        }
        if (Boolean.FALSE.equals(declared.get(McpToolAnnotations.DESTRUCTIVE)) && DELETE_VERBS.contains(action.verb())) {
            found.add(new Contradiction(name, McpToolAnnotations.DESTRUCTIVE, false, RULE_NOT_DESTRUCTIVE_DELETES,
                    "destructiveHint is false, but " + action.evidence() + " the tool deletes something", pending));
        }
        if (Boolean.FALSE.equals(declared.get(McpToolAnnotations.OPEN_WORLD))) {
            String param = ADDRESS_VERBS.contains(action.verb()) ? addressParam(inputSchema) : null;
            if (WEB_VERBS.contains(action.verb()) || param != null) {
                found.add(new Contradiction(name, McpToolAnnotations.OPEN_WORLD, false, RULE_CLOSED_WORLD_FETCHES,
                        "openWorldHint is false, but " + action.evidence() + " the tool "
                                + (param != null ? "fetches the address in its \"" + param + "\" parameter"
                                                 : "reads the web"),
                        pending));
            }
        }
        return found;
    }

    /** The verb the tool acts by, and where it was read. */
    private record Action(String verb, String evidence) {
    }

    /** The first known verb in the name; failing that, the description's first word, if it is a known verb. */
    private static Action action(String name, String description) {
        for (String word : words(name)) {
            if (isVerb(word)) {
                return new Action(word, "its name \"" + name + "\" says");
            }
        }
        if (description != null) {
            String first = description.strip().split("[^A-Za-z]+", 2)[0];
            String verb = verbOf(first.toLowerCase(Locale.ROOT));
            if (verb != null) {
                return new Action(verb, "its description starts \"" + first + "\":");
            }
        }
        return null;
    }

    /** {@code deleteUser}, {@code delete-user} and {@code delete_user} all give {@code delete} and {@code user}. */
    static List<String> words(String name) {
        List<String> words = new ArrayList<>();
        if (name == null) {
            return words;
        }
        String spaced = name.replaceAll("([a-z0-9])([A-Z])", "$1 $2");
        for (String word : spaced.split("[^A-Za-z0-9]+")) {
            if (!word.isEmpty()) {
                words.add(word.toLowerCase(Locale.ROOT));
            }
        }
        return words;
    }

    /** A description's first word as a verb: {@code deletes} and {@code publishes} read as delete and publish. */
    private static String verbOf(String word) {
        if (word.isEmpty()) {
            return null;
        }
        if (isVerb(word)) {
            return word;
        }
        if (word.endsWith("es") && isVerb(word.substring(0, word.length() - 2))) {
            return word.substring(0, word.length() - 2);
        }
        if (word.endsWith("s") && isVerb(word.substring(0, word.length() - 1))) {
            return word.substring(0, word.length() - 1);
        }
        return null;
    }

    private static boolean isVerb(String word) {
        return WRITE_VERBS.contains(word) || READ_VERBS.contains(word);
    }

    /** The name of a top-level {@code url} or {@code uri} parameter, or {@code null}. */
    private static String addressParam(Map<String, Object> inputSchema) {
        if (inputSchema != null && inputSchema.get("properties") instanceof Map<?, ?> properties) {
            for (Object key : properties.keySet()) {
                if (key instanceof String param && ADDRESS_PARAMS.contains(param.toLowerCase(Locale.ROOT))) {
                    return param;
                }
            }
        }
        return null;
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        java.util.HashSet<String> all = new java.util.HashSet<>(a);
        all.addAll(b);
        return Set.copyOf(all);
    }
}
