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

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * The MCP extensions this gateway can relay, and which of them owns a {@code _meta} key. Built once from the
 * {@link McpExtensionRelay} beans, and Tasks when the gateway can seal task ids.
 */
public final class McpExtensionRelays {

    /** No extension is relayed. */
    public static final McpExtensionRelays NONE = new McpExtensionRelays(java.util.List.of());

    /**
     * The {@code _meta} keys the core protocol reserves (MCP 2026-07-28, base protocol § {@code _meta}), and the
     * server's identity in a result. They are never extension data.
     */
    public static final Set<String> CORE_META_KEYS = Set.of(
            "progressToken",
            "io.modelcontextprotocol/protocolVersion",
            "io.modelcontextprotocol/clientInfo",
            "io.modelcontextprotocol/clientCapabilities",
            "io.modelcontextprotocol/logLevel",
            "io.modelcontextprotocol/subscriptionId",
            "io.modelcontextprotocol/serverInfo",
            "traceparent", "tracestate", "baggage");

    /** "Official extensions define additional {@code _meta} keys under the {@code io.modelcontextprotocol/} prefix." */
    public static final String OFFICIAL_PREFIX = "io.modelcontextprotocol/";

    private final Map<String, McpExtensionRelay> byId;
    private final Map<String, String> ownerOfMetaKey;

    public McpExtensionRelays(Collection<McpExtensionRelay> relays) {
        Map<String, McpExtensionRelay> ids = new LinkedHashMap<>();
        Map<String, String> owners = new LinkedHashMap<>();
        if (relays != null) {
            for (McpExtensionRelay relay : relays) {
                if (ids.putIfAbsent(relay.id(), relay) != null) {
                    throw new IllegalStateException("Two relays describe the MCP extension " + relay.id());
                }
                for (String key : relay.metaKeys()) {
                    if (CORE_META_KEYS.contains(key)) {
                        throw new IllegalStateException("The MCP extension " + relay.id()
                                + " claims the core _meta key " + key);
                    }
                    String other = owners.putIfAbsent(key, relay.id());
                    if (other != null) {
                        throw new IllegalStateException("The MCP extensions " + other + " and " + relay.id()
                                + " both claim the _meta key " + key);
                    }
                }
            }
        }
        this.byId = Collections.unmodifiableMap(ids);
        this.ownerOfMetaKey = Collections.unmodifiableMap(owners);
    }

    /** The identifiers of the extensions relayed. */
    public Set<String> ids() {
        return byId.keySet();
    }

    public boolean relays(String id) {
        return byId.containsKey(id);
    }

    /** The extension a {@code _meta} key belongs to, or {@code null} when no relayed extension defines it. */
    public String ownerOf(String metaKey) {
        return ownerOfMetaKey.get(metaKey);
    }

    /** The extra {@code resultType} values the given extensions add. */
    public Set<String> resultTypes(Collection<String> extensionIds) {
        Set<String> types = new LinkedHashSet<>();
        if (extensionIds != null) {
            for (String id : extensionIds) {
                McpExtensionRelay relay = byId.get(id);
                if (relay != null) {
                    types.addAll(relay.resultTypes());
                }
            }
        }
        return types;
    }
}
