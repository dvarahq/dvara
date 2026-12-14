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
package com.dvarahq.a2a.core.streaming;

import com.dvarahq.core.pii.PiiEnforcer;

import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * Extracts and rewrites the scannable text of an A2A SSE event. An A2A {@code message/stream}
 * event is a JSON-RPC object whose human text lives in {@code parts[].text} arrays — nested under
 * {@code result.message}, {@code result.status.message}, {@code result.artifact}, or a direct
 * message. This walks the tree to (a) concatenate that text for scanning, and (b) rewrite each
 * {@code parts[].text} in place (used to apply PII redaction before the event is re-emitted).
 */
public final class A2aStreamText {

    private A2aStreamText() {
    }

    /**
     * Puts {@code newText} into the FIRST {@code parts[].text} and blanks every other one.
     *
     * <p>Used when a PII value spans two events and the redaction that removes it therefore spans
     * them too. A placeholder cannot be cut in half, so the enforced text of both events is written
     * into the earlier one and the later one is emptied. Content and order are preserved; what is
     * lost is the part boundary, which is the price of not emitting half a value.</p>
     *
     * <p>Only reached on the spanning path. The ordinary case rewrites each part separately and
     * keeps the structure exactly.</p>
     */
    public static void replaceAll(Object node, String newText) {
        boolean[] first = {true};
        rewrite(node, t -> {
            if (first[0]) {
                first[0] = false;
                return newText;
            }
            return "";
        });
    }

    /**
     * Every {@code parts[].text} node in the tree, in traversal order.
     *
     * <p>The streaming guard needs the nodes themselves, not their concatenation, so it can map an
     * enforced string back to the exact parts it came from. Writing the whole enforced text into the
     * first part and blanking the rest — which is what {@link #replaceAll} does — moves content
     * between messages, artifacts and status updates, and a test that concatenates the output cannot
     * see it happen.</p>
     */
    @SuppressWarnings("unchecked")
    public static List<TextNode> textNodes(Object node) {
        List<TextNode> out = new java.util.ArrayList<>();
        collectNodes(node, "", out);
        return out;
    }

    /**
     * A {@code parts[].text} node and the object it belongs to.
     *
     * <p>The owner matters because of how the guard joins text for scanning. Consecutive events
     * carrying the same object are a CONTINUATION — a message streamed in deltas — so they are joined
     * with nothing between them, which is what lets a value split across events be detected. Two
     * different objects are not a continuation: a message followed by an artifact is two things, and
     * joining them with nothing invents a value at the junction. {@code alice@example.com} followed
     * by {@code important} reads as one address, so redacting it consumes the first word of an
     * unrelated artifact.</p>
     */
    public record TextNode(Map<String, Object> node, String owner, int partIndex,
                          Map<String, Object> ownerObject) {
    }

    @SuppressWarnings("unchecked")
    private static void collectNodes(Object node, String owner, List<TextNode> out) {
        if (node instanceof Map<?, ?> map) {
            Object parts = map.get("parts");
            if (parts instanceof List<?> list) {
                for (int i = 0; i < list.size(); i++) {
                    Object part = list.get(i);
                    if (part instanceof Map<?, ?> pm && pm.get("text") instanceof String t && !t.isEmpty()) {
                        // ownerObject is the map HOLDING the parts array — where messageId and
                        // artifactId live, which is what decides grouping.
                        out.add(new TextNode((Map<String, Object>) pm, owner, i,
                                (Map<String, Object>) map));
                    }
                }
            }
            for (Map.Entry<String, Object> e : ((Map<String, Object>) map).entrySet()) {
                collectNodes(e.getValue(), "parts".equals(e.getKey()) ? owner : e.getKey(), out);
            }
        } else if (node instanceof List<?> list) {
            for (Object v : list) {
                collectNodes(v, owner, out);
            }
        }
    }

    /** Concatenate every {@code parts[].text} string found anywhere in the event tree. */
    public static String extract(Object node) {
        StringBuilder sb = new StringBuilder();
        collect(node, sb);
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static void collect(Object node, StringBuilder sb) {
        if (node instanceof Map<?, ?> map) {
            Object parts = map.get("parts");
            if (parts instanceof List<?> list) {
                for (Object part : list) {
                    if (part instanceof Map<?, ?> pm && pm.get("text") instanceof String t && !t.isEmpty()) {
                        if (!sb.isEmpty()) sb.append(' ');
                        sb.append(t);
                    }
                }
            }
            for (Object v : ((Map<String, Object>) map).values()) {
                collect(v, sb);
            }
        } else if (node instanceof List<?> list) {
            for (Object v : list) {
                collect(v, sb);
            }
        }
    }

    /**
     * Rewrite every {@code parts[].text} in place by applying {@code op} (typically
     * {@link PiiEnforcer#enforceBlob} bound to a workspace). The operator may throw — e.g. a BLOCK
     * PII action throws a {@code GatewayException}, which propagates so the caller can terminate
     * the stream. Returns {@code true} if any text was changed.
     */
    @SuppressWarnings("unchecked")
    public static boolean rewrite(Object node, UnaryOperator<String> op) {
        boolean changed = false;
        if (node instanceof Map<?, ?> rawMap) {
            Map<String, Object> map = (Map<String, Object>) rawMap;
            Object parts = map.get("parts");
            if (parts instanceof List<?> list) {
                for (Object part : list) {
                    if (part instanceof Map<?, ?> pmRaw) {
                        Map<String, Object> pm = (Map<String, Object>) pmRaw;
                        if (pm.get("text") instanceof String t && !t.isEmpty()) {
                            String rewritten = op.apply(t);
                            if (!t.equals(rewritten)) {
                                pm.put("text", rewritten);
                                changed = true;
                            }
                        }
                    }
                }
            }
            for (Object v : map.values()) {
                changed |= rewrite(v, op);
            }
        } else if (node instanceof List<?> list) {
            for (Object v : list) {
                changed |= rewrite(v, op);
            }
        }
        return changed;
    }
    /**
     * Rewrites every string inside the {@code data} of every data part in the tree, in place, by applying
     * {@code op}; returns {@code true} if any changed. {@link #rewrite} covers {@code parts[].text}; this covers the
     * other part kind that carries readable content. A v1.0 data part may hold any JSON value, a bare string
     * included. File content ({@code bytes} / {@code raw}) is binary and is not read, at either version. The operator
     * may throw (BLOCK), which propagates.
     */
    @SuppressWarnings("unchecked")
    public static boolean rewriteData(Object node, UnaryOperator<String> op) {
        boolean changed = false;
        if (node instanceof Map<?, ?> rawMap) {
            Map<String, Object> map = (Map<String, Object>) rawMap;
            if (map.get("parts") instanceof List<?> list) {
                for (Object part : list) {
                    if (part instanceof Map<?, ?> pmRaw && isDataPart((Map<String, Object>) pmRaw)) {
                        Map<String, Object> pm = (Map<String, Object>) pmRaw;
                        boolean[] any = {false};
                        Object rewritten = rewriteLeaves(pm.get("data"), op, any);
                        if (any[0]) {
                            pm.put("data", rewritten);
                            changed = true;
                        }
                    }
                }
            }
            for (Object v : map.values()) {
                changed |= rewriteData(v, op);
            }
        } else if (node instanceof List<?> list) {
            for (Object v : list) {
                changed |= rewriteData(v, op);
            }
        }
        return changed;
    }

    /**
     * One string inside the {@code data} of a data part, with the place it came from and a way to put a new
     * value back.
     *
     * <p>The streaming guard scans these as it scans {@code parts[].text}, so a stream is checked like a single answer
     * ({@link #rewriteData} covers the single answer). Each one is a value of its own: unlike text deltas, data is not
     * streamed in pieces, so it is never joined with another string.</p>
     *
     * @param owner     the key that holds the {@code parts} array, as {@link TextNode#owner()}
     * @param partIndex the part's index in that array
     * @param pointer   where the string sits inside {@code data}, as a JSON pointer ({@code ""} for a bare string)
     * @param text      the string
     * @param set       writes a new value in place of the string
     */
    public record DataLeaf(String owner, int partIndex, String pointer, String text,
                           java.util.function.Consumer<String> set) {
    }

    /** Every non-empty string inside every data part in the tree, in traversal order. */
    public static List<DataLeaf> dataLeaves(Object node) {
        List<DataLeaf> out = new java.util.ArrayList<>();
        collectData(node, "", out);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void collectData(Object node, String owner, List<DataLeaf> out) {
        if (node instanceof Map<?, ?> rawMap) {
            Map<String, Object> map = (Map<String, Object>) rawMap;
            if (map.get("parts") instanceof List<?> list) {
                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i) instanceof Map<?, ?> pmRaw && isDataPart((Map<String, Object>) pmRaw)) {
                        Map<String, Object> pm = (Map<String, Object>) pmRaw;
                        int part = i;
                        leaves(pm.get("data"), "", v -> pm.put("data", v), owner, part, out);
                    }
                }
            }
            for (Map.Entry<String, Object> e : map.entrySet()) {
                collectData(e.getValue(), "parts".equals(e.getKey()) ? owner : e.getKey(), out);
            }
        } else if (node instanceof List<?> list) {
            for (Object v : list) {
                collectData(v, owner, out);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void leaves(Object node, String pointer, java.util.function.Consumer<String> set, String owner,
                               int part, List<DataLeaf> out) {
        if (node instanceof String s) {
            if (!s.isEmpty()) {
                out.add(new DataLeaf(owner, part, pointer, s, set));
            }
        } else if (node instanceof Map<?, ?> rawMap) {
            Map<String, Object> map = (Map<String, Object>) rawMap;
            for (Map.Entry<String, Object> e : map.entrySet()) {
                String key = e.getKey();
                leaves(e.getValue(), pointer + "/" + key.replace("~", "~0").replace("/", "~1"),
                        v -> map.put(key, v), owner, part, out);
            }
        } else if (node instanceof List<?> rawList) {
            List<Object> list = (List<Object>) rawList;
            for (int i = 0; i < list.size(); i++) {
                int at = i;
                leaves(list.get(i), pointer + "/" + i, v -> list.set(at, v), owner, part, out);
            }
        }
    }

    private static boolean isDataPart(Map<String, Object> part) {
        Object kind = part.get("kind");
        return part.get("data") != null && (kind == null ? part.get("text") == null && part.get("file") == null
                : "data".equals(kind));
    }

    @SuppressWarnings("unchecked")
    private static Object rewriteLeaves(Object node, UnaryOperator<String> op, boolean[] changed) {
        if (node instanceof String s) {
            if (s.isEmpty()) {
                return s;
            }
            String r = op.apply(s);
            if (!s.equals(r)) {
                changed[0] = true;
                return r;
            }
            return s;
        }
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<String, Object> e : ((Map<String, Object>) map).entrySet()) {
                Object r = rewriteLeaves(e.getValue(), op, changed);
                if (r != e.getValue()) {
                    e.setValue(r);
                }
            }
            return node;
        }
        if (node instanceof List<?> list) {
            List<Object> l = (List<Object>) list;
            for (int i = 0; i < l.size(); i++) {
                Object r = rewriteLeaves(l.get(i), op, changed);
                if (r != l.get(i)) {
                    l.set(i, r);
                }
            }
            return node;
        }
        return node;
    }
}
