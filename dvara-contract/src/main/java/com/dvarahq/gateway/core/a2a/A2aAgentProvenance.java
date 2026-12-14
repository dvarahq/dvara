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
package com.dvarahq.gateway.core.a2a;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * Where an A2A agent came from: the catalog entry it was registered from. Mirrors {@code McpServerProvenance}.
 *
 * <p>A record, not a control. It says what the operator chose to trust: the catalog source, the entry and the version
 * the catalog listed. The gateway calls the endpoint the operator gave and checks the card the peer serves, so none
 * of this is checked against the running agent. An agent registered by hand has none. The control plane only: the config
 * bundle does not carry it.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class A2aAgentProvenance {

    /** The catalog source the entry came from. */
    private String source;

    /** The catalog entry's row id ({@code catalog_entries.id}). */
    private String catalogEntryId;

    /** The entry's id in its source. */
    private String externalId;

    /** The version the catalog listed, when it listed one. */
    private String version;

    /** When the agent was registered from the entry. */
    private Instant recordedAt;
}
