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

import java.util.function.Consumer;

/**
 * Tells the MCP plane that its configuration changed, so it drops what it holds and reads again.
 *
 * <p>A subscriber is called with the area that changed: {@link #SERVERS} for MCP servers, {@link #POLICIES} for
 * policies; other areas may be named and are ignored by a subscriber that does not know them. A gateway that reads
 * {@code gateway.yaml} gets its changes from the file.
 */
public interface McpConfigChanges {

    /** The MCP servers, or virtual servers, changed. */
    String SERVERS = "mcp_servers";

    /** The policies changed. */
    String POLICIES = "policies";

    /** Calls {@code onChange} with the area each time the configuration changes. */
    void subscribe(Consumer<String> onChange);
}
