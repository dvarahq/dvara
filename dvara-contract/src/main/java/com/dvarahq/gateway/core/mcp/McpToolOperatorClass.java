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
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * What a person decided about one tool of an MCP server:
 * whether a call of it is consequential, and whether what it returns is trusted. Each is true, false or unset; unset
 * leaves the decision to the tool's hints.
 *
 * <p>The limit stands: the gateway cannot see inside the model, so this setting decides whether content from the tool
 * counts as untrusted when it is <em>present</em>, never whether it caused anything. It is a claim by a person, kept
 * with who made it, and the server's own hints stay beside it.
 *
 * <p>Where it sits in the order, strongest first: the workspace's {@code mcp.provenance.exempt} list, its
 * {@code consequential} and {@code trusted} lists, this setting, the hints with contradictions applied, the cautious
 * defaults. It is stored with the tool in the server's synced catalog and carried to every pod in the config bundle; a
 * re-sync never changes it. Only an added field: a gateway that does not know it reads the hints and the lists.
 *
 * @param consequential true: a call of the tool is consequential; false: it is not; null: the hints decide
 * @param trusted       true: what the tool returns is trusted; false: it is not; null: the hints decide
 * @param setBy         who set it (the person's user id), as recorded by the control plane
 * @param setAt         when, ISO-8601
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record McpToolOperatorClass(Boolean consequential, Boolean trusted, String setBy, String setAt) {
}
