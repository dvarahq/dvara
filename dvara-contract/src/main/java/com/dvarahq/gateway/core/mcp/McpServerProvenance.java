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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * Where an MCP server came from: the discovery catalog entry it was registered from.
 *
 * <p>A record, not a control. It says what the operator chose to trust: the catalog source, the entry, its kind
 * (a hosted endpoint, a package or an image), its install reference and the version the catalog listed. The gateway
 * calls the URL the operator gave, so none of this is checked against the running server; the server's own reported
 * identity is ({@link McpServerIdentity}). A server registered by hand has none.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class McpServerProvenance {

    /** The catalog source: {@code OFFICIAL}, {@code CURATED} or {@code DOCKER}. */
    private String source;

    /** The catalog entry's row id. */
    private String catalogEntryId;

    /** The entry's id in its source (the registry name, the Docker slug). */
    private String externalId;

    /** {@code REMOTE}, {@code PACKAGE} or {@code IMAGE}. */
    private String kind;

    /** The package or image the entry names ({@code npm:@scope/name}, an image reference); null for a remote entry. */
    private String installRef;

    /** The version the catalog listed, when it listed one. */
    private String version;

    /** When the server was registered from the entry. */
    private Instant recordedAt;
}
