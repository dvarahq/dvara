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

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code dvara.mcp-gateway.extensions.*}: the MCP extensions a workspace without its own
 * {@code mcp.extensions.allowed} setting may use. Empty, the default, allows none.
 */
@ConfigurationProperties("dvara.mcp-gateway.extensions")
public class McpExtensionProperties {

    /** Entries: {@code vendor-prefix/name}, {@code vendor-prefix/*} or {@code vendor-prefix/name@version}. */
    private List<String> allowed = new ArrayList<>();

    public List<String> getAllowed() {
        return allowed;
    }

    public void setAllowed(List<String> allowed) {
        this.allowed = allowed != null ? allowed : new ArrayList<>();
    }
}
