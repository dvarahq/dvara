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
package com.dvarahq.mcp.core.auth;

/** The result of checking an MCP caller's credential or its right to an operation. */
public sealed interface McpAuthOutcome {

    /** The credential is good; {@code caller} says whose it is. */
    record Authenticated(McpCaller caller) implements McpAuthOutcome {
    }

    /**
     * The request is refused.
     *
     * @param status        401 for a missing or bad credential, 403 for a good one without the scope
     * @param code          DVARA's error code, e.g. {@code MCP_TOKEN_INVALID}
     * @param message       safe to show the caller; never contains the credential
     * @param bearerError   the RFC 6750 {@code error} for the challenge ({@code invalid_token},
     *                      {@code insufficient_scope}), or null when no credential was presented
     * @param requiredScope the scope the operation needs, for an {@code insufficient_scope} challenge
     */
    record Refused(int status, String code, String message, String bearerError, String requiredScope)
            implements McpAuthOutcome {
    }
}
