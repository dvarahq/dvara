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

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class McpToolDefinition {

    private String name;
    private String description;
    private Map<String, Object> inputSchema;

    /**
     * The tool's declared {@code outputSchema}, verbatim. JSON Schema, 2020-12 unless it names
     * another dialect in {@code $schema}; null when the tool declares none. Structured results are checked
     * against it, and it is passed through to clients in {@code tools/list}.
     */
    private Map<String, Object> outputSchema;

    /**
     * The tool's declared annotations — {@code readOnlyHint}, {@code destructiveHint},
     * {@code idempotentHint}, {@code openWorldHint} — carried verbatim from the server.
     *
     * <p>Held as a map rather than four booleans on purpose. The MCP specification is explicit
     * that these are <em>hints</em>, not guarantees: a server may declare whatever it likes, and
     * a future revision may add fields. Modelling them as typed booleans would silently discard
     * anything unrecognised, and what a server claimed is exactly the thing later governance has
     * to be able to re-read. Absent when the server declared none — an empty map and a missing
     * one are different claims.</p>
     *
     * <p>{@code ToolCatalogTextExtractor} reads them for the tool-poisoning scan. They are also the
     * claims governance polices: a policy can match each hint ({@link McpToolAnnotations}), the hints in force are
     * on each tool call's audit record, and a change to one on a re-sync is held for an operator's approval. These
     * are the <b>approved</b> annotations: the ones in force.</p>
     */
    private Map<String, Object> annotations;

    /**
     * A person's setting of whether the tool is consequential and whether its results are trusted
     * ({@link McpToolOperatorClass}), stored with the tool and kept across re-syncs. The {@link #annotations} stay
     * beside it, unchanged. Null when nobody set it, and then not written, so a catalog without one serializes as it
     * did before.
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private McpToolOperatorClass operatorClass;

    /**
     * Annotations a re-sync read that change a hint, held until an operator approves them. Approving is
     * releasing the server's quarantine, which moves these into {@link #annotations}. Null when nothing is pending,
     * and then not written, so a catalog with nothing pending serializes as it did before.
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Map<String, Object> pendingAnnotations;

    /**
     * The pinned hash of the definition in force: {@code sha256:} over the canonical JSON of the description,
     * the input schema and the output schema ({@link McpToolDefinitions#hash}). Set at sync; a re-sync whose hash
     * differs is held for approval. Null on a catalog synced before it existed, and then not written.
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String definitionHash;

    /**
     * A changed definition a re-sync read, held until it is approved. The description and schemas above stay
     * in force, so agents keep seeing the approved text. Null when nothing is pending, and then not written.
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private PendingDefinition pendingDefinition;

    /**
     * The tool's MCP Apps metadata: {@code resourceUri} (a {@code ui://} template) and {@code visibility}
     * ({@code model}, {@code app}), from the tool's {@code _meta.ui}. Kept only when the workspace allows MCP Apps
     * ({@code io.modelcontextprotocol/ui}) and the server declares it; every other {@code _meta} key is dropped. Part
     * of the pinned definition when present. Null otherwise, and then not written.
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Map<String, Object> ui;

    /**
     * The pinned hash of the {@code ui://} template {@link #ui} points to, read at sync: {@code sha256:} over
     * the HTML and the template's {@code _meta.ui}. The gateway serves the template only while it still has this hash.
     * Part of the pinned definition when present; null when the tool has no template or it could not be read.
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String uiResourceHash;

    /** The parts of a tool's definition that a re-sync changed and that wait for approval. */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PendingDefinition {
        private String description;
        private Map<String, Object> inputSchema;
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private Map<String, Object> outputSchema;
        private String definitionHash;
        /** the held MCP Apps metadata and template hash; null when the tool has none. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private Map<String, Object> ui;
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private String uiResourceHash;
    }
}