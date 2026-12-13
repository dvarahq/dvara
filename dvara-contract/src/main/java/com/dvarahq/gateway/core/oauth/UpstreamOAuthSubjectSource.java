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
package com.dvarahq.gateway.core.oauth;

import java.util.Locale;

/**
 * where a token exchange takes the caller's token from (RFC 8693 {@code subject_token}).
 */
public enum UpstreamOAuthSubjectSource {

    /** The {@code X-Dvara-Delegated-Authorization} header. The default, and the only source on A2A. */
    DELEGATED_HEADER,

    /**
     * MCP only: the OAuth access token the caller presented to the gateway itself, which the gateway verified. Issued
     * for DVARA, it is the textbook subject of an exchange; the MCP specification forbids passing it through, and
     * exchanging it is the allowed route. A caller that presented an API key has no such token and is refused.
     */
    CALLER_OAUTH_TOKEN;

    /** The value a form or file names, ignoring case; null or blank is null (the default). */
    public static UpstreamOAuthSubjectSource fromString(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("The subject token source must be DELEGATED_HEADER or "
                    + "CALLER_OAUTH_TOKEN.");
        }
    }
}
