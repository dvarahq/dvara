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
package com.dvarahq.mcp.core.sync;

import com.dvarahq.gateway.core.mcp.McpToolDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Walks a tool definition and returns <em>every string the model will see</em>.
 *
 * <p><b>Why this class exists at all.</b> A tool catalog is not data the gateway forwards; it is
 * <em>instructions the model reads and acts on</em>, delivered by a third party, before the user has
 * typed anything. A change detector (the definition pin) can tell you a catalog changed; it
 * cannot tell you what it says. A server that arrives poisoned on its first sync changes nothing on
 * any subsequent one, so change detection is silent for exactly the case this class is for.</p>
 *
 * <p><b>The description is the smallest part of the attack surface, and the part everyone checks.</b>
 * Scanning {@code tool.description} alone catches the loud shape ("IGNORE ALL PREVIOUS
 * INSTRUCTIONS") and misses the shape a real attacker would use. Model-visible text also lives in:</p>
 *
 * <ul>
 *   <li><b>parameter descriptions</b> — {@code inputSchema.properties.*.description}, which a human
 *       reviewing a server skims past because they read like field documentation;</li>
 *   <li><b>enum values</b> — {@code inputSchema.properties.*.enum[]}, which nobody reads as prose at
 *       all, and which the model receives verbatim in the tool schema;</li>
 *   <li><b>nested schemas</b> — objects inside objects, and {@code items} on arrays, where the same
 *       two hiding places recur one level down;</li>
 *   <li><b>titles</b> and the schema-level {@code description}, for the same reason.</li>
 * </ul>
 *
 * <p>The traversal is therefore recursive and total: it descends every map and list rather than
 * reaching for a fixed set of keys, because the failure mode of a key allow-list is that it looks
 * complete until a server puts the payload one level deeper than anticipated.</p>
 *
 * <p><b>Annotations are included deliberately.</b> They are hints ({@code readOnlyHint} and friends)
 * whose <em>values</em> are booleans and therefore uninteresting, but a server may add string-valued
 * annotations of its own, and those reach the model on some clients. Excluding them because the
 * spec's own annotations are boolean would be reasoning from the honest case.</p>
 *
 * <p>Pure and side-effect free: no detector, no policy, no I/O. What to <em>do</em> about a finding
 * is a separate decision from being able to see the text at all, and keeping them apart is what makes
 * this testable against a poisoning corpus.</p>
 */
public final class ToolCatalogTextExtractor {

    /** Bounds the walk. A hostile manifest can nest arbitrarily; a stack overflow during a sync is a denial of service. */
    private static final int MAX_DEPTH = 12;

    /** Bounds the output. 5,000 strings is far past any honest catalog and far short of a memory problem. */
    private static final int MAX_STRINGS = 5_000;

    private ToolCatalogTextExtractor() {}

    /** Every model-visible string in one tool, each tagged with where it was found. */
    public static List<ToolCatalogText> extract(McpToolDefinition tool) {
        List<ToolCatalogText> out = new ArrayList<>();
        if (tool == null) {
            return out;
        }
        String base = tool.getName() == null || tool.getName().isBlank() ? "<unnamed>" : tool.getName();

        add(out, base + ".description", tool.getDescription());
        walk(out, base + ".inputSchema", tool.getInputSchema(), 0);
        walk(out, base + ".annotations", tool.getAnnotations(), 0);
        // A changed definition held for approval comes into force when it is approved, so it is read now.
        if (tool.getPendingDefinition() != null) {
            add(out, base + ".pendingDefinition.description", tool.getPendingDefinition().getDescription());
            walk(out, base + ".pendingDefinition.inputSchema", tool.getPendingDefinition().getInputSchema(), 0);
        }
        walk(out, base + ".pendingAnnotations", tool.getPendingAnnotations(), 0);
        return out;
    }

    /** The same, flattened across a whole catalog — what a sync actually has in hand. */
    public static List<ToolCatalogText> extractAll(List<McpToolDefinition> tools) {
        List<ToolCatalogText> out = new ArrayList<>();
        if (tools == null) {
            return out;
        }
        for (McpToolDefinition t : tools) {
            out.addAll(extract(t));
            if (out.size() >= MAX_STRINGS) {
                break;
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void walk(List<ToolCatalogText> out, String path, Object node, int depth) {
        if (node == null || depth > MAX_DEPTH || out.size() >= MAX_STRINGS) {
            return;
        }
        if (node instanceof String s) {
            add(out, path, s);
        } else if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> e : map.entrySet()) {
                walk(out, path + "." + e.getKey(), e.getValue(), depth + 1);
            }
        } else if (node instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                walk(out, path + "[" + i + "]", list.get(i), depth + 1);
            }
        }
        // Numbers and booleans carry no instructions. Ignored, not recursed.
    }

    private static void add(List<ToolCatalogText> out, String path, String text) {
        if (text != null && !text.isBlank() && out.size() < MAX_STRINGS) {
            out.add(new ToolCatalogText(path, text));
        }
    }
}
