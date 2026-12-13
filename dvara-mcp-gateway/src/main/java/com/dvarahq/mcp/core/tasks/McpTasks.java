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
package com.dvarahq.mcp.core.tasks;

import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.mcp.core.extension.McpExtensionRelay;

import java.util.Map;
import java.util.Set;

/**
 * The MCP Tasks extension, as the gateway relays it.
 *
 * <p>MCP 2026-07-28, Tasks extension: "This extension is identified as: {@code io.modelcontextprotocol/tasks}." It
 * "allows a server to respond to a {@code tools/call} request with an asynchronous task handle instead of a final
 * result", and "introduces three methods: {@code tasks/get}, {@code tasks/update}, and {@code tasks/cancel}; a
 * polymorphic-result discriminator ({@code resultType: "task"})". There is no {@code tasks/list}: "Because there is no
 * {@code tasks/list}, a server cannot inadvertently leak the existence of one caller's tasks to another."</p>
 *
 * <p>Tasks were experimental in the core of 2025-11-25. They are not served on a handshake revision.</p>
 */
public final class McpTasks {

    /** The extension identifier. */
    public static final String EXTENSION_ID = "io.modelcontextprotocol/tasks";

    /** The result type of a {@code CreateTaskResult}. */
    public static final String RESULT_TYPE = "task";

    public static final String GET = "tasks/get";
    public static final String UPDATE = "tasks/update";
    public static final String CANCEL = "tasks/cancel";

    /** The methods the extension adds, which the gateway serves on {@code /mcp}. */
    public static final Set<String> METHODS = Set.of(GET, UPDATE, CANCEL);

    /** "The following methods currently support task-augmented execution: {@code tools/call}". */
    public static final Set<String> AUGMENTED_METHODS = Set.of("tools/call");

    /**
     * The relay: no {@code _meta} keys (the 2026-07-28 extension defines none; the 2025-11-25
     * {@code related-task} key stays removed), and the result type {@code task}.
     */
    public static final McpExtensionRelay RELAY = new McpExtensionRelay(EXTENSION_ID, Set.of(), Set.of(RESULT_TYPE));

    /** MCP's "Missing Required Client Capability". */
    public static final int MISSING_CAPABILITY = -32021;

    /** MCP's "Invalid params", which the extension gives an unknown or expired task. */
    public static final int INVALID_PARAMS = -32602;

    /** The {@code data} of a {@value #MISSING_CAPABILITY} error, naming the extension, as the extension shows it. */
    public static final Map<String, Object> REQUIRED_CAPABILITIES =
            Map.of("requiredCapabilities", Map.of("extensions", Map.of(EXTENSION_ID, Map.of())));

    private McpTasks() {
    }

    /**
     * Who the caller of an authenticated request is, for a task: {@code key:<api key id>}, or
     * {@code oauth:<issuer> <subject>} for an access token. {@code null} when neither is known, and then the caller can
     * neither create nor use a task.
     */
    public static String ownerOf(McpRequest request) {
        if (request.getApiKeyId() != null && !request.getApiKeyId().isBlank()) {
            return "key:" + request.getApiKeyId();
        }
        if ("oauth".equals(request.getAuthMethod()) && request.getAuthIssuer() != null
                && request.getUserId() != null) {
            return "oauth:" + request.getAuthIssuer() + " " + request.getUserId();
        }
        return null;
    }
}
