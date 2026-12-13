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
package com.dvarahq.mcp.core.schema;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Tool-schema validation on the MCP plane.
 *
 * <p>Arguments are checked against the tool's {@code inputSchema} before policy runs and are refused when
 * they do not conform ({@code BLOCK}, the default: MCP 2026-07-28 says servers <i>"MUST validate all tool
 * inputs"</i>, and the gateway is the server its clients talk to). Structured results are checked against
 * {@code outputSchema} and, by default, recorded rather than refused ({@code FLAG}): a result the upstream
 * already produced is not the caller's error, and refusing it would turn every schema drift upstream into
 * an outage.</p>
 */
@Getter
@Setter
@ConfigurationProperties("dvara.mcp-gateway.tool-schema")
public class McpToolSchemaProperties {

    public enum Action {
        /** Refuse the call (input) or the result (output), and record the decision. */
        BLOCK,
        /** Let it through, and record the decision. */
        FLAG,
        /** Do not validate. */
        OFF
    }

    /** Validate tool schemas at all. */
    private boolean enabled = true;

    /** What a {@code tools/call} whose arguments fail the tool's {@code inputSchema} gets. */
    private Action inputAction = Action.BLOCK;

    /** What a structured result that fails the tool's {@code outputSchema} gets. */
    private Action outputAction = Action.FLAG;

    /** Deepest nesting a schema may have before it is refused as unusable. */
    private int maxSchemaDepth = 64;

    /** Most nodes (objects, arrays and values) a schema may have. */
    private int maxSchemaNodes = 10_000;

    public Action effectiveInputAction() {
        return enabled ? inputAction : Action.OFF;
    }

    public Action effectiveOutputAction() {
        return enabled ? outputAction : Action.OFF;
    }
}
