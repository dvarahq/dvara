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

import java.util.Base64;

/**
 * The pin check every gateway has: a TLS key pin as people type it.
 *
 * <p>A server that is not what it is pinned to is refused; the operator re-pins it in {@code gateway.yaml}. Holding the
 * change for someone to approve is not part of this check: see {@link McpServerQuarantine}.
 */
public final class McpServerPinCheck {

    /** The SHA-256 of a public key in base64: 32 bytes, 44 characters. */
    private static final int KEY_HASH_BYTES = 32;

    private McpServerPinCheck() {
    }

    /**
     * A TLS key pin in its stored form, from what a person typed: standard base64, with an optional {@code sha256/}
     * prefix (the form {@code openssl} recipes and HPKP use) and surrounding space removed.
     *
     * @return the stored form, or null for a blank value
     * @throws IllegalArgumentException when it is not the base64 of a 32-byte SHA-256
     */
    public static String normalizeTlsKeyPin(String typed) {
        if (typed == null || typed.isBlank()) {
            return null;
        }
        String t = typed.strip();
        if (t.regionMatches(true, 0, "sha256/", 0, 7)) {
            t = t.substring(7).strip();
        }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(t);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "The TLS key pin must be the base64 SHA-256 of the server's public key (44 characters).");
        }
        if (raw.length != KEY_HASH_BYTES) {
            throw new IllegalArgumentException(
                    "The TLS key pin must be the base64 SHA-256 of the server's public key (44 characters).");
        }
        return Base64.getEncoder().encodeToString(raw);
    }
}
