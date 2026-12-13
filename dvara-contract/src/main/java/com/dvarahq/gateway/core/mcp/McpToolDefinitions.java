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

import com.dvarahq.gateway.core.canonical.CanonicalJson;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The pinned definition of a tool: what a model reads to decide whether and how to call it.
 *
 * <p>A tool's description, input schema and output schema are text and structure a server chooses, and a server can
 * change them after an operator approved it: the rug-pull. So each sync pins a hash of the three, and a re-sync whose
 * hash differs holds the new definition until it is approved. The hash is over canonical JSON (keys sorted), so the
 * order a server lists properties in changes nothing. The annotations are not part of it: they are checked by the value
 * of each hint ({@link McpToolAnnotations}).
 *
 * <p>A tool with MCP Apps metadata adds two more parts, its {@code ui} and the hash of the {@code ui://}
 * template it points to. They are added only when present, so the hash of a tool without them is unchanged.
 */
public final class McpToolDefinitions {

    public static final String DESCRIPTION = "description";
    public static final String INPUT_SCHEMA = "inputSchema";
    public static final String OUTPUT_SCHEMA = "outputSchema";
    /** The tool's MCP Apps metadata and the hash of its template, reported together as one part. */
    public static final String UI = "ui";
    static final String UI_RESOURCE_HASH = "uiResourceHash";

    private static final CanonicalJson CANONICAL = new CanonicalJson();

    private McpToolDefinitions() {
    }

    /** {@code sha256:…} over the canonical JSON of a description, an input schema and an output schema. */
    public static String hash(String description, Map<String, Object> inputSchema, Map<String, Object> outputSchema) {
        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put(DESCRIPTION, description);
        definition.put(INPUT_SCHEMA, inputSchema);
        definition.put(OUTPUT_SCHEMA, outputSchema);
        return CANONICAL.contentHash(definition);
    }

    /**
     * The same, with a tool's MCP Apps parts. Each is added only when present, so a tool without them hashes
     * exactly as {@link #hash(String, Map, Map)} does and a catalog pinned before 1.8.9 stays pinned.
     */
    public static String hash(String description, Map<String, Object> inputSchema, Map<String, Object> outputSchema,
                              Map<String, Object> ui, String uiResourceHash) {
        if (ui == null && uiResourceHash == null) {
            return hash(description, inputSchema, outputSchema);
        }
        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put(DESCRIPTION, description);
        definition.put(INPUT_SCHEMA, inputSchema);
        definition.put(OUTPUT_SCHEMA, outputSchema);
        if (ui != null) {
            definition.put(UI, ui);
        }
        if (uiResourceHash != null) {
            definition.put(UI_RESOURCE_HASH, uiResourceHash);
        }
        return CANONICAL.contentHash(definition);
    }

    /** The hash of the definition a tool carries in force. */
    public static String hash(McpToolDefinition tool) {
        return hash(tool.getDescription(), tool.getInputSchema(), tool.getOutputSchema(), tool.getUi(),
                tool.getUiResourceHash());
    }

    /** The pinned hash of a stored tool: the one it carries, or, for a catalog synced before pinning, its hash now. */
    public static String pinned(McpToolDefinition stored) {
        return stored.getDefinitionHash() != null ? stored.getDefinitionHash() : hash(stored);
    }

    /** Which of the three parts differ between two definitions, compared canonically. */
    public static List<String> changed(McpToolDefinition approved, McpToolDefinition claimed) {
        List<String> changed = new ArrayList<>();
        if (!Objects.equals(approved.getDescription(), claimed.getDescription())) {
            changed.add(DESCRIPTION);
        }
        if (!sameJson(approved.getInputSchema(), claimed.getInputSchema())) {
            changed.add(INPUT_SCHEMA);
        }
        if (!sameJson(approved.getOutputSchema(), claimed.getOutputSchema())) {
            changed.add(OUTPUT_SCHEMA);
        }
        if (!sameJson(approved.getUi(), claimed.getUi())
                || !Objects.equals(approved.getUiResourceHash(), claimed.getUiResourceHash())) {
            changed.add(UI);
        }
        return changed;
    }

    /** Whether any tool in a catalog has a definition waiting for approval. */
    public static boolean anyPending(List<McpToolDefinition> catalog) {
        return catalog != null && catalog.stream().anyMatch(t -> t.getPendingDefinition() != null);
    }

    /**
     * Approves every pending definition in a catalog: each becomes the definition in force, and its hash the pinned
     * one. Called when a quarantine is released, or a workspace admin approves the changes.
     *
     * @return the names of the tools whose definitions were approved
     */
    public static List<String> approvePending(List<McpToolDefinition> catalog) {
        List<String> approved = new ArrayList<>();
        if (catalog == null) {
            return approved;
        }
        for (McpToolDefinition tool : catalog) {
            McpToolDefinition.PendingDefinition pending = tool.getPendingDefinition();
            if (pending != null) {
                tool.setDescription(pending.getDescription());
                tool.setInputSchema(pending.getInputSchema());
                tool.setOutputSchema(pending.getOutputSchema());
                tool.setUi(pending.getUi());
                tool.setUiResourceHash(pending.getUiResourceHash());
                tool.setDefinitionHash(pending.getDefinitionHash() != null ? pending.getDefinitionHash()
                        : hash(pending.getDescription(), pending.getInputSchema(), pending.getOutputSchema(),
                                pending.getUi(), pending.getUiResourceHash()));
                tool.setPendingDefinition(null);
                approved.add(tool.getName());
            }
        }
        return approved;
    }

    /** Whether a server has tools a sync held for approval because they were new. */
    public static boolean anyHeld(McpServer server) {
        return server != null && server.getPendingTools() != null && !server.getPendingTools().isEmpty();
    }

    /**
     * Approves the tools a sync held because they were new: each is added to {@code catalog}, pinned as it was
     * held, in place of a tool with the same name, and the server holds nothing after. Called when a platform role
     * approves them or releases a quarantine, or a workspace admin approves the changes.
     *
     * @param catalog the catalog to add them to; changed in place, so it must be modifiable
     * @return the names of the tools approved
     */
    public static List<String> approveHeld(McpServer server, List<McpToolDefinition> catalog) {
        List<String> approved = new ArrayList<>();
        if (!anyHeld(server)) {
            return approved;
        }
        for (McpToolDefinition tool : server.getPendingTools()) {
            if (tool == null || tool.getName() == null) {
                continue;
            }
            catalog.removeIf(t -> t != null && tool.getName().equals(t.getName()));
            if (tool.getDefinitionHash() == null) {
                tool.setDefinitionHash(hash(tool));
            }
            catalog.add(tool);
            approved.add(tool.getName());
        }
        server.setPendingTools(null);
        return approved;
    }

    /** A copy of a catalog whose tools can be changed without changing the original's (maps are shared). */
    public static List<McpToolDefinition> copyOf(List<McpToolDefinition> catalog) {
        List<McpToolDefinition> copy = new ArrayList<>();
        if (catalog == null) {
            return copy;
        }
        for (McpToolDefinition t : catalog) {
            copy.add(McpToolDefinition.builder().name(t.getName()).description(t.getDescription())
                    .inputSchema(t.getInputSchema()).outputSchema(t.getOutputSchema())
                    .annotations(t.getAnnotations()).pendingAnnotations(t.getPendingAnnotations())
                    .ui(t.getUi()).uiResourceHash(t.getUiResourceHash())
                    .definitionHash(t.getDefinitionHash()).pendingDefinition(t.getPendingDefinition()).build());
        }
        return copy;
    }

    private static boolean sameJson(Object a, Object b) {
        if (a == null || b == null) {
            return a == b;
        }
        return java.util.Arrays.equals(CANONICAL.canonicalize(a), CANONICAL.canonicalize(b));
    }
}
