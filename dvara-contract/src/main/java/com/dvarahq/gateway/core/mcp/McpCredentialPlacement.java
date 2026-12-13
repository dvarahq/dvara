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

/**
 * Where an MCP server's credential goes on each upstream request. The same on every transport and on the
 * tool sync.
 */
public enum McpCredentialPlacement {

    /** {@code Authorization: Bearer <credential>}. The default, and the only choice in early releases. */
    BEARER,

    /**
     * A named header, such as {@code X-API-Key: <credential>}, optionally with a scheme in front of the value, such as
     * {@code Authorization: Token <credential>}.
     */
    HEADER,

    /**
     * {@code Authorization: Basic <base64(user:password)>}. The secret the credential reference names holds
     * {@code user:password}, so both parts stay in the secret store.
     */
    BASIC;

    /** The placement a form or file names, ignoring case; null or blank is null (the default, Bearer). */
    public static McpCredentialPlacement fromString(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return valueOf(value.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Credential placement must be BEARER, HEADER or BASIC.");
        }
    }
}
