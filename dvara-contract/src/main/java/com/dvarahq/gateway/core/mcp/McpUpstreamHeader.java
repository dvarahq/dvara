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

/**
 * One extra header the gateway sends to an MCP server on each request.
 *
 * <p>{@link #value} means what {@link #kind} says. A {@link Kind#SECRET} header stores a credential reference, never
 * the secret: the value is resolved on each call, as {@link McpServer#getCredentialRef()} is, and is never stored on
 * the server, shown, exported, logged or audited.
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class McpUpstreamHeader {

    public enum Kind {
        /** {@link #value} is sent as it is. Not a secret: shown on the server page and exported. */
        LITERAL,
        /** {@link #value} is a credential reference; the secret it names is sent. */
        SECRET,
        /**
         * {@link #value} is a template with placeholders filled from the caller, such as {@code {{user.id}}}, so the
         * server can scope the call to that user. A placeholder the caller has no value for refuses the call.
         */
        TEMPLATE
    }

    private String name;
    private Kind kind;
    private String value;
}
