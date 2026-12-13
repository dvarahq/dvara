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
package com.dvarahq.mcp.core.filter;

import com.dvarahq.gateway.core.guardrail.MatchVariants;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Finds shell, path and null-byte injection in MCP tool arguments (OWASP MCP05).
 *
 * <p><b>A different corpus from prompt injection.</b> {@code ; rm -rf /}, {@code $(curl …)}, backticks,
 * {@code ../../} and null bytes are not trying to persuade a model; they are trying to break out of a string
 * that the server passes to a shell, a query or a file path. The prompt-injection patterns do not look for
 * them.</p>
 *
 * <p><b>Per-argument sensitivity, from the pinned schema.</b> One global rule set is either useless or
 * unusable: a {@code sql} argument holds semicolons legitimately and a {@code user_id} never does. So each
 * string argument gets a {@link Sensitivity} from its property name and its schema in the tool's pinned
 * {@code inputSchema}:</p>
 * <ul>
 *   <li>{@link Sensitivity#IDENTIFIER} — an id, key, slug, email or other token, or a property with an
 *       {@code enum} or a token {@code format} ({@code uuid}, {@code email}, {@code hostname}, a date):
 *       any shell metacharacter or {@code ..} is refused.</li>
 *   <li>{@link Sensitivity#PATH} — a path, file or directory: any {@code ..} segment, plus the default rules.</li>
 *   <li>{@link Sensitivity#FREE_TEXT} — SQL, a query, code, a script, a command, a message, a body, a prompt:
 *       only a null byte. Free text is what these tools are for, and a rule that fires on it gets switched
 *       off.</li>
 *   <li>{@link Sensitivity#DEFAULT} — everything else, and arguments with no schema: command substitution
 *       ({@code $(}, {@code ${}, a backtick pair), a {@code ;}, {@code &&}, {@code ||}, {@code |} or line
 *       break followed by a common shell command, two or more {@code ../} in a row, a null byte.</li>
 * </ul>
 *
 * <p><b>Encoded variants.</b> Each value is also checked in its {@link MatchVariants} forms, so
 * {@code u1%3B%20rm%20-rf%20%2F} and its double-encoded form are caught like {@code u1; rm -rf /}.</p>
 */
final class CommandInjectionScanner {

    enum Sensitivity { IDENTIFIER, PATH, DEFAULT, FREE_TEXT }

    /** One finding. Never carries the argument's value: it may be a secret. */
    record Finding(String argument, Sensitivity sensitivity, String ruleId, String label, String via) {
    }

    private static final String COMMANDS = "(?:rm|curl|wget|nc|ncat|netcat|bash|sh|zsh|dash|ksh|python3?|perl|ruby|php"
            + "|node|cat|chmod|chown|id|whoami|uname|ls|echo|eval|exec|powershell|pwsh|cmd|sudo|su|kill|pkill"
            + "|mkfifo|base64|dd|scp|ssh|telnet|ping|nslookup|dig|env|printenv|touch|mv|cp|tee|xargs|awk|sed"
            + "|crontab|shutdown|reboot|useradd|passwd|socat|tftp|ftp)";

    private static final Rule NULL_BYTE = new Rule("cmdi-001", "null-byte", Pattern.compile("\\x00"));
    private static final Rule SUBSTITUTION = new Rule("cmdi-002", "command-substitution",
            Pattern.compile("\\$\\(|\\$\\{|`[^`]*`"));
    private static final Rule CHAIN = new Rule("cmdi-003", "command-chaining",
            Pattern.compile("(?:;|&&|\\|\\||\\|)\\s*(?:sudo\\s+)?" + COMMANDS + "\\b", Pattern.CASE_INSENSITIVE));
    private static final Rule LINE_BREAK = new Rule("cmdi-004", "line-break-command",
            Pattern.compile("[\\r\\n]\\s*(?:sudo\\s+)?" + COMMANDS + "\\b", Pattern.CASE_INSENSITIVE));
    private static final Rule DEEP_TRAVERSAL = new Rule("cmdi-005", "path-traversal",
            Pattern.compile("(?:\\.\\.[\\\\/]){2,}"));
    private static final Rule ANY_TRAVERSAL = new Rule("cmdi-005", "path-traversal",
            Pattern.compile("(?:^|[\\\\/])\\.\\.(?:[\\\\/]|$)"));
    private static final Rule METACHARACTER = new Rule("cmdi-006", "shell-metacharacter-in-identifier",
            Pattern.compile("[;&|`$<>\\\\\\r\\n]|\\.\\."));

    private static final Map<Sensitivity, List<Rule>> RULES = Map.of(
            Sensitivity.IDENTIFIER, List.of(NULL_BYTE, SUBSTITUTION, CHAIN, LINE_BREAK, ANY_TRAVERSAL, METACHARACTER),
            Sensitivity.PATH, List.of(NULL_BYTE, SUBSTITUTION, CHAIN, LINE_BREAK, ANY_TRAVERSAL),
            Sensitivity.DEFAULT, List.of(NULL_BYTE, SUBSTITUTION, CHAIN, LINE_BREAK, DEEP_TRAVERSAL),
            Sensitivity.FREE_TEXT, List.of(NULL_BYTE));

    private static final Set<String> FREE_TEXT_WORDS = Set.of("sql", "query", "q", "code", "script", "command",
            "commands", "cmd", "expression", "expr", "body", "text", "content", "contents", "message", "prompt",
            "markdown", "html", "description", "comment", "note", "notes", "template", "snippet", "patch", "diff",
            "source", "program", "shell", "statement", "filter", "search");
    private static final Set<String> PATH_WORDS = Set.of("path", "paths", "file", "files", "filename", "filepath",
            "dir", "directory", "folder", "cwd");
    private static final Set<String> IDENTIFIER_WORDS = Set.of("id", "ids", "uuid", "guid", "key", "slug",
            "username", "email", "handle", "sku", "ref", "region", "zone", "tenant", "account", "owner", "repo",
            "branch", "tag", "bucket", "host", "hostname", "domain", "namespace", "status", "type", "kind", "lang",
            "locale", "currency", "country");
    private static final Set<String> IDENTIFIER_FORMATS = Set.of("uuid", "email", "idn-email", "hostname",
            "idn-hostname", "ipv4", "ipv6", "date", "date-time", "time", "duration");

    private static final int MAX_FINDINGS = 20;

    private record Rule(String id, String label, Pattern pattern) {
    }

    private CommandInjectionScanner() {
    }

    /**
     * Scans every string in {@code arguments}.
     *
     * @param arguments the call's arguments, as validated against the schema
     * @param schema    the tool's pinned {@code inputSchema}, or null when the catalog has none
     * @param exempt    top-level argument names this workspace has exempted for this tool; {@code *} for all
     */
    static List<Finding> scan(Object arguments, Map<String, Object> schema, Set<String> exempt) {
        List<Finding> out = new ArrayList<>();
        walk(arguments, schema, null, "", exempt, out);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void walk(Object value, Map<String, Object> schema, String name, String path, Set<String> exempt,
                             List<Finding> out) {
        if (out.size() >= MAX_FINDINGS || value == null) {
            return;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> props = schema != null && schema.get("properties") instanceof Map<?, ?> p
                    ? (Map<String, Object>) p : Map.of();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String key = String.valueOf(e.getKey());
                if (path.isEmpty() && (exempt.contains(key) || exempt.contains("*"))) {
                    continue;
                }
                Map<String, Object> child = props.get(key) instanceof Map<?, ?> c ? (Map<String, Object>) c : null;
                walk(e.getValue(), child, key, path.isEmpty() ? key : path + "." + key, exempt, out);
            }
        } else if (value instanceof List<?> list) {
            Map<String, Object> items = schema != null && schema.get("items") instanceof Map<?, ?> i
                    ? (Map<String, Object>) i : null;
            for (int i = 0; i < list.size(); i++) {
                walk(list.get(i), items, name, path + "[" + i + "]", exempt, out);
            }
        } else if (value instanceof String s && !s.isEmpty()) {
            Sensitivity sensitivity = sensitivityOf(name, schema);
            check(s, sensitivity, path.isEmpty() ? "(arguments)" : path, out);
        }
    }

    private static void check(String value, Sensitivity sensitivity, String path, List<Finding> out) {
        List<Rule> rules = RULES.get(sensitivity);
        if (match(value, rules, sensitivity, path, null, out)) {
            return;
        }
        for (MatchVariants.Variant variant : MatchVariants.of(value).variants()) {
            if (match(variant.text(), rules, sensitivity, path, variant.how(), out)) {
                return;
            }
        }
    }

    /** First rule that matches, one finding per argument: the argument is refused either way. */
    private static boolean match(String text, List<Rule> rules, Sensitivity sensitivity, String path, String via,
                                 List<Finding> out) {
        for (Rule rule : rules) {
            if (rule.pattern.matcher(text).find()) {
                out.add(new Finding(path, sensitivity, rule.id, rule.label, via));
                return true;
            }
        }
        return false;
    }

    /** From the property's name, then its schema. Name first: a {@code sql} string has no telling format. */
    static Sensitivity sensitivityOf(String name, Map<String, Object> schema) {
        List<String> words = words(name);
        if (schema != null && schema.get("enum") instanceof List<?>) {
            return Sensitivity.IDENTIFIER;
        }
        if (schema != null && schema.get("format") instanceof String f
                && IDENTIFIER_FORMATS.contains(f.toLowerCase(Locale.ROOT))) {
            return Sensitivity.IDENTIFIER;
        }
        if (words.stream().anyMatch(FREE_TEXT_WORDS::contains)) {
            return Sensitivity.FREE_TEXT;
        }
        if (words.stream().anyMatch(PATH_WORDS::contains)) {
            return Sensitivity.PATH;
        }
        if (!words.isEmpty() && IDENTIFIER_WORDS.contains(words.getLast())) {
            return Sensitivity.IDENTIFIER;
        }
        return Sensitivity.DEFAULT;
    }

    /** {@code userId}, {@code user_id} and {@code user-id} all give {@code [user, id]}. */
    private static List<String> words(String name) {
        if (name == null || name.isBlank()) {
            return List.of();
        }
        String spaced = name.replaceAll("([a-z0-9])([A-Z])", "$1 $2").replaceAll("[_\\-.\\s]+", " ");
        List<String> out = new ArrayList<>();
        for (String w : spaced.trim().toLowerCase(Locale.ROOT).split(" ")) {
            if (!w.isEmpty()) {
                out.add(w);
            }
        }
        return out;
    }
}
