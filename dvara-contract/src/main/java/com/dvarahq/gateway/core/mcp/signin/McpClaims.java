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
package com.dvarahq.gateway.core.mcp.signin;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Reads a claim from a token's claims by name. A name is first looked up as written, so a namespaced claim such as
 * Auth0's {@code https://example.com/dvara_workspace} works. When there is no claim of that exact name, a name with
 * dots is read as a path into nested objects, so Keycloak's {@code realm_access.roles} works.
 */
public final class McpClaims {

    private McpClaims() {
    }

    /** The claim's value, or null when the token has none. */
    public static Object find(Map<String, ?> claims, String name) {
        if (claims == null || name == null || name.isBlank()) {
            return null;
        }
        if (claims.containsKey(name)) {
            return claims.get(name);
        }
        if (!name.contains(".")) {
            return null;
        }
        Object current = claims;
        for (String part : name.split("\\.")) {
            if (!(current instanceof Map<?, ?> map) || !map.containsKey(part)) {
                return null;
            }
            current = map.get(part);
        }
        return current;
    }

    /** The claim as one text value, or null when it is missing, blank or not text. */
    public static String text(Map<String, ?> claims, String name) {
        return find(claims, name) instanceof String s && !s.isBlank() ? s : null;
    }

    /**
     * The claim as a list of words: a space-separated string ({@code scope}, Entra's {@code scp}) or an array of
     * strings ({@code permissions}, {@code roles}, Okta's {@code scp}). Anything else gives none.
     */
    public static List<String> words(Map<String, ?> claims, String name) {
        Object value = find(claims, name);
        List<String> out = new ArrayList<>();
        if (value instanceof String s) {
            Arrays.stream(s.trim().split("\\s+")).filter(v -> !v.isBlank()).forEach(out::add);
        } else if (value instanceof List<?> list) {
            list.stream().filter(String.class::isInstance).map(String.class::cast)
                    .filter(v -> !v.isBlank()).forEach(out::add);
        }
        return out;
    }
}
