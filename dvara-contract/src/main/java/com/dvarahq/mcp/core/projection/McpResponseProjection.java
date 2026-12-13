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
package com.dvarahq.mcp.core.projection;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Removes the fields of a tool result that a workspace did not say it needs (OWASP MCP10 over-sharing).
 *
 * <p>Two workspace keys, both operator keys in {@code Workspace.metadata}:</p>
 * <ul>
 *   <li>{@value #MODE_KEY}: {@code off} (also when unset), {@code discover} or {@code enforce}. {@code discover}
 *       records the fields each result carries, and what {@code enforce} would remove, and changes nothing.
 *       {@code enforce} removes them.</li>
 *   <li>{@value #TOOLS_KEY}: a map from {@code <server id>/<tool name>} to the fields to keep: a list, or one string
 *       separated by commas or spaces. A tool with no entry is left alone, so the control is adopted one tool at a
 *       time.</li>
 * </ul>
 *
 * <p>A field is a dot path from the top of the result ({@code customer.email}). Arrays are passed through: the path
 * {@code orders.id} keeps {@code id} in every element of {@code orders}. A path keeps the field and everything under
 * it. A {@code *} in a path matches any one key. A field the tool's output schema marks {@code required} is always
 * kept, so a result that met its schema still does; the record says which were kept that way.</p>
 *
 * <p>The record holds paths, never values. A result's keys can be data, so a path segment that neither the
 * output schema nor the keep-list names is recorded as {@code *}: {@code customers.*.email}, not the email address
 * the server used as a key. Counts are of the real fields.</p>
 *
 * <p>Pure functions; the filter decides when to call them.</p>
 */
public final class McpResponseProjection {

    public static final String MODE_KEY = "mcp.response-projection.mode";
    public static final String TOOLS_KEY = "mcp.response-projection.tools";

    /** At most this many field names go on one record; the rest are counted. */
    public static final int MAX_RECORDED_FIELDS = 200;
    /** Fields deeper than this are not walked: they are kept or removed with their parent. */
    public static final int MAX_DEPTH = 16;

    /** A tool name as MCP allows it, and a server id, joined by one slash. */
    private static final Pattern TOOL_KEY = Pattern.compile("[^/\\s]{1,200}/[^\\s]{1,256}");
    /** One dot path: names without spaces or dots, joined by dots. */
    private static final Pattern FIELD = Pattern.compile("[^.\\s,]{1,200}(\\.[^.\\s,]{1,200}){0,15}");

    public enum Mode { OFF, DISCOVER, ENFORCE }

    private McpResponseProjection() {
    }

    /**
     * The mode a stored value means. Unset or blank is {@link Mode#OFF}. A value that is none of the three reads as
     * {@link Mode#DISCOVER}: it records and removes nothing, so a typo neither breaks a tool nor hides the evidence.
     */
    public static Mode mode(Object value) {
        if (value == null || value.toString().isBlank()) {
            return Mode.OFF;
        }
        return switch (value.toString().trim().toLowerCase(Locale.ROOT)) {
            case "off" -> Mode.OFF;
            case "discover" -> Mode.DISCOVER;
            case "enforce" -> Mode.ENFORCE;
            default -> Mode.DISCOVER;
        };
    }

    /** The fields to keep for one tool, or null when the workspace lists none for it. */
    public static List<String> fieldsFor(Object tools, String serverId, String toolName) {
        if (!(tools instanceof Map<?, ?> map) || serverId == null || toolName == null) {
            return null;
        }
        Object value = map.get(serverId + "/" + toolName);
        if (value == null) {
            return null;
        }
        List<String> fields = new ArrayList<>();
        for (String field : entries(value)) {
            if (FIELD.matcher(field).matches()) {
                fields.add(field);
            }
        }
        return fields;
    }

    /** What is wrong with the two keys; empty when they may be saved. Every writer refuses on these. */
    public static List<String> problems(Map<String, Object> settings) {
        List<String> problems = new ArrayList<>();
        if (settings == null) {
            return problems;
        }
        Object mode = settings.get(MODE_KEY);
        if (mode != null && !mode.toString().isBlank()) {
            String m = mode.toString().trim().toLowerCase(Locale.ROOT);
            if (!m.equals("off") && !m.equals("discover") && !m.equals("enforce")) {
                problems.add(MODE_KEY + " must be 'off', 'discover' or 'enforce', not '" + abbreviate(m) + "'");
            }
        }
        Object tools = settings.get(TOOLS_KEY);
        if (tools == null) {
            return problems;
        }
        if (!(tools instanceof Map<?, ?> map)) {
            problems.add(TOOLS_KEY + " must be a map from '<server id>/<tool name>' to the fields to keep");
            return problems;
        }
        for (Map.Entry<?, ?> e : map.entrySet()) {
            String key = String.valueOf(e.getKey());
            if (!TOOL_KEY.matcher(key).matches()) {
                problems.add(TOOLS_KEY + ": '" + abbreviate(key) + "' is not '<server id>/<tool name>'");
                continue;
            }
            List<String> fields = entries(e.getValue());
            if (fields.isEmpty()) {
                problems.add(TOOLS_KEY + ": '" + abbreviate(key) + "' lists no fields to keep");
            }
            for (String field : fields) {
                if (!FIELD.matcher(field).matches()) {
                    problems.add(TOOLS_KEY + ": '" + abbreviate(key) + "' has a field that is not a dot path: '"
                            + abbreviate(field) + "'");
                }
            }
        }
        return problems;
    }

    /**
     * The names a record may hold as they are: those the tool's output schema declares and those the workspace's
     * keep-list names. A result's own keys are data as often as they are names (a map from email address to
     * customer), so a key neither of them names is recorded as {@code *}. Arrays are passed through, as in paths.
     */
    public static final class Declared {
        private final Map<String, Declared> children = new LinkedHashMap<>();

        /** @param schema the tool's output schema, or null; @param fields the keep-list, or null */
        public static Declared of(Map<String, Object> schema, List<String> fields) {
            Declared root = new Declared();
            root.addSchema(schema, 0);
            if (fields != null) {
                for (String field : fields) {
                    Declared n = root;
                    for (String part : field.split("\\.")) {
                        n = n.children.computeIfAbsent(part, k -> new Declared());
                    }
                }
            }
            return root;
        }

        private void addSchema(Map<String, Object> schema, int depth) {
            if (schema == null || depth >= MAX_DEPTH) {
                return;
            }
            Map<String, Object> properties = asMap(schema.get("properties"));
            if (properties != null) {
                for (Map.Entry<String, Object> e : properties.entrySet()) {
                    children.computeIfAbsent(e.getKey(), k -> new Declared()).addSchema(asMap(e.getValue()),
                            depth + 1);
                }
            }
            // An array's items sit at the array's own path.
            addSchema(asMap(schema.get("items")), depth + 1);
            // Keys a schema allows by pattern or as additional properties are the server's to choose: data, so *.
            Map<String, Object> additional = asMap(schema.get("additionalProperties"));
            Map<String, Object> patterns = asMap(schema.get("patternProperties"));
            if (additional != null || (patterns != null && !patterns.isEmpty())) {
                Declared any = children.computeIfAbsent("*", k -> new Declared());
                any.addSchema(additional, depth + 1);
                if (patterns != null) {
                    for (Object pattern : patterns.values()) {
                        any.addSchema(asMap(pattern), depth + 1);
                    }
                }
            }
        }
    }

    /**
     * Field paths as they may be recorded, and how many real fields they stand for. {@link #names()} are the
     * recorded paths; {@link #count()} counts the distinct paths the result really had, which are never kept.
     */
    public static final class Paths {
        private final TreeSet<String> names = new TreeSet<>();
        private final Set<String> real = new HashSet<>();

        private void add(Path path) {
            names.add(path.recorded);
            real.add(path.real);
        }

        public TreeSet<String> names() {
            return names;
        }

        public int count() {
            return real.size();
        }

        public boolean isEmpty() {
            return real.isEmpty();
        }

        public void addAll(Paths other) {
            names.addAll(other.names);
            real.addAll(other.real);
        }
    }

    /** A place in a result: the path as it may be recorded, the real one (only counted), and what is declared there. */
    private record Path(String recorded, String real, Declared declared) {

        static Path root(Declared declared) {
            return new Path("", "", declared);
        }

        Path child(String key) {
            // The real path joins keys with a character no recorded path holds, so two keys never collide.
            String realChild = real.isEmpty() ? key : real + "\0" + key;
            Declared exact = declared == null ? null : declared.children.get(key);
            if (exact != null && !"*".equals(key)) {
                return new Path(join(recorded, key), realChild, exact);
            }
            // Not named by the schema or the keep-list: maybe data, so not written (BR-002, the safe side).
            Declared any = declared == null ? null : declared.children.get("*");
            return new Path(join(recorded, "*"), realChild, any);
        }
    }

    /** Every field a value carries, as dot paths, arrays passed through; undeclared keys as {@code *}. */
    public static void observe(Object value, Declared declared, Paths into) {
        observe(value, Path.root(declared), into, 0);
    }

    private static void observe(Object value, Path prefix, Paths into, int depth) {
        if (depth >= MAX_DEPTH) {
            return;
        }
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> e : map.entrySet()) {
                Path path = prefix.child(String.valueOf(e.getKey()));
                into.add(path);
                observe(e.getValue(), path, into, depth + 1);
            }
        } else if (value instanceof List<?> list) {
            for (Object item : list) {
                observe(item, prefix, into, depth + 1);
            }
        }
    }

    /**
     * The fields a value carries that its output schema does not declare, where the schema lists its properties.
     * Such a field's own key is recorded as {@code *} unless the keep-list names it.
     */
    public static void undeclared(Object value, Map<String, Object> schema, Declared declared, Paths into) {
        undeclared(value, schema, Path.root(declared), into, 0);
    }

    private static void undeclared(Object value, Map<String, Object> schema, Path prefix, Paths into, int depth) {
        if (schema == null || depth >= MAX_DEPTH) {
            return;
        }
        if (value instanceof Map<?, ?> map && schema.get("properties") instanceof Map<?, ?> properties) {
            // A schema with patternProperties declares fields by pattern; not judged here.
            boolean byPattern = schema.get("patternProperties") instanceof Map<?, ?> p && !p.isEmpty();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String key = String.valueOf(e.getKey());
                Path path = prefix.child(key);
                Object child = properties.get(key);
                if (child == null) {
                    if (!byPattern) {
                        into.add(path);
                    }
                } else {
                    undeclared(e.getValue(), asMap(child), path, into, depth + 1);
                }
            }
        } else if (value instanceof List<?> list && schema.get("items") instanceof Map<?, ?> items) {
            for (Object item : list) {
                undeclared(item, asMap(items), prefix, into, depth + 1);
            }
        }
    }

    /** What a projection did: the result, and the paths of what it removed and of what it kept only for the schema. */
    public record Outcome(Object value, Paths stripped, Paths keptRequired) {
    }

    /**
     * Keeps the named fields of a value, and the fields its schema requires. The input is not changed. A {@code *}
     * in a field path matches any one key, so {@code customers.*.email} keeps the email under every customer.
     *
     * @param value  the result: a map, a list of maps, or anything else (returned as it is)
     * @param fields the dot paths to keep
     * @param schema the tool's output schema, or null
     */
    public static Outcome project(Object value, List<String> fields, Map<String, Object> schema) {
        Node tree = new Node();
        for (String field : fields) {
            Node n = tree;
            for (String part : field.split("\\.")) {
                n = n.children.computeIfAbsent(part, k -> new Node());
            }
            n.whole = true;
        }
        Paths stripped = new Paths();
        Paths keptRequired = new Paths();
        Object projected = project(value, tree, schema, Path.root(Declared.of(schema, fields)), stripped,
                keptRequired, 0);
        return new Outcome(projected, stripped, keptRequired);
    }

    private static Object project(Object value, Node tree, Map<String, Object> schema, Path prefix,
                                  Paths stripped, Paths keptRequired, int depth) {
        if (tree.whole || depth >= MAX_DEPTH) {
            return value;
        }
        if (value instanceof List<?> list) {
            Map<String, Object> items = schema == null ? null : asMap(schema.get("items"));
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(project(item, tree, items, prefix, stripped, keptRequired, depth + 1));
            }
            return out;
        }
        if (!(value instanceof Map<?, ?> map)) {
            return value;
        }
        Map<String, Object> properties = schema == null ? null : asMap(schema.get("properties"));
        List<String> required = schema != null && schema.get("required") instanceof List<?> r
                ? r.stream().map(String::valueOf).toList() : List.of();
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : map.entrySet()) {
            String key = String.valueOf(e.getKey());
            Path path = prefix.child(key);
            Map<String, Object> childSchema = properties == null ? null : asMap(properties.get(key));
            Node child = tree.children.get(key);
            if (child == null) {
                child = tree.children.get("*");
            }
            if (child != null) {
                out.put(key, project(e.getValue(), child, childSchema, path, stripped, keptRequired, depth + 1));
            } else if (required.contains(key)) {
                // Kept for the schema: only what the schema requires under it, so a valid result stays valid.
                keptRequired.add(path);
                out.put(key, project(e.getValue(), new Node(), childSchema, path, stripped, keptRequired, depth + 1));
            } else {
                stripped.add(path);
            }
        }
        return out;
    }

    /** The first {@link #MAX_RECORDED_FIELDS} names, in order. */
    public static List<String> capped(Collection<String> names) {
        return names.stream().limit(MAX_RECORDED_FIELDS).toList();
    }

    private static List<String> entries(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof Collection<?> c) {
            for (Object o : c) {
                if (o != null && !o.toString().isBlank()) {
                    out.add(o.toString().trim());
                }
            }
        } else if (value != null) {
            for (String s : value.toString().split("[,\\s]+")) {
                if (!s.isBlank()) {
                    out.add(s.trim());
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    private static String join(String prefix, String key) {
        return prefix.isEmpty() ? key : prefix + "." + key;
    }

    private static String abbreviate(String value) {
        return value.length() > 64 ? value.substring(0, 64) + "…" : value;
    }

    private static final class Node {
        private final Map<String, Node> children = new LinkedHashMap<>();
        private boolean whole;
    }
}
