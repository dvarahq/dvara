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
package com.dvarahq.mcp.core.registry;

/**
 * The old name of the MCP server cache. The cache is now {@link com.dvarahq.gateway.core.mcp.McpServerCache}, an
 * open interface whose default holds lookups in this gateway's memory. This name stays for one release so that code
 * built on this module, which mocks the cache by its old name, keeps compiling; nothing in this module uses it.
 *
 * @deprecated use {@link com.dvarahq.gateway.core.mcp.McpServerCache}
 */
@Deprecated(forRemoval = true)
public interface McpServerCache extends com.dvarahq.gateway.core.mcp.McpServerCache {
}
