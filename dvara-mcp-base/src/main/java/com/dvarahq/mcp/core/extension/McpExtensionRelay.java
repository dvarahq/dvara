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
package com.dvarahq.mcp.core.extension;

import java.util.Set;

/**
 * An MCP extension the gateway can carry between a caller and an upstream server, and the data it defines.
 *
 * <p>MCP 2026-07-28: "Official extensions define additional {@code _meta} keys under the
 * {@code io.modelcontextprotocol/} prefix, and third-party extensions use their own vendor prefix", and "Extensions MAY
 * add additional {@code ResultType} values". Each extension defines its own data, so the gateway can only relay an
 * extension it has a description of. This is that description. An extension with one is granted like one the gateway
 * serves itself; its data is passed back only on a call where it was negotiated with the upstream, and removed on any
 * other.</p>
 *
 * <p>One extension is described today: Tasks ({@code McpTasks.RELAY}). Each other one is added when the gateway
 * learns to carry it (MCP Apps), with whatever else it needs (its methods, its own checks).</p>
 *
 * @param id          the extension identifier, {@code vendor-prefix/name}
 * @param metaKeys    the {@code _meta} keys the extension defines in results
 * @param resultTypes the {@code resultType} values the extension adds, accepted only when it is negotiated
 */
public record McpExtensionRelay(String id, Set<String> metaKeys, Set<String> resultTypes) {

    public McpExtensionRelay {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("An MCP extension relay needs the extension's identifier");
        }
        metaKeys = metaKeys != null ? Set.copyOf(metaKeys) : Set.of();
        resultTypes = resultTypes != null ? Set.copyOf(resultTypes) : Set.of();
    }
}
