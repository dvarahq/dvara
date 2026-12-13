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
package com.dvarahq.gateway.core.auth;

import java.util.Collection;
import java.util.List;

/**
 * The one audience rule for a user's token that another program presents on the user's behalf: on the
 * gateway (A2A and MCP {@code X-Dvara-Delegated-Authorization}) and at the control plane's token exchange (the
 * {@code subject_token}). The token is accepted only when its {@code aud} names one of the audiences configured for
 * its issuer. An issuer with no audience configured has its tokens refused: fail safe, never open.
 */
public final class UserTokenAudiences {

    /** The refusal of a token issued for another app, or whose issuer has no audience configured. */
    public static final String WRONG_AUDIENCE = "USER_TOKEN_WRONG_AUDIENCE";

    /** The refusal of a token that names another workspace than the caller's. */
    public static final String WRONG_WORKSPACE = "USER_TOKEN_WRONG_WORKSPACE";

    private UserTokenAudiences() {
    }

    /**
     * Why the token's audience is not accepted, or null when it is.
     *
     * @param tokenAudience the token's {@code aud}, as a list
     * @param accepted      the audiences configured for its issuer; null or empty refuses every token
     */
    public static String problem(List<String> tokenAudience, Collection<String> accepted) {
        if (accepted == null || accepted.stream().noneMatch(a -> a != null && !a.isBlank())) {
            return "No audience is configured for the token's issuer, so its tokens are refused";
        }
        if (tokenAudience != null) {
            for (String aud : tokenAudience) {
                for (String a : accepted) {
                    if (aud != null && a != null && normal(aud).equals(normal(a))) {
                        return null;
                    }
                }
            }
        }
        return "The token was issued for another app (its aud names none of " + String.join(", ",
                accepted.stream().filter(a -> a != null && !a.isBlank()).toList()) + ")";
    }

    /** Trimmed, without trailing slashes, so {@code https://gw/mcp/} and {@code https://gw/mcp} are one audience. */
    static String normal(String value) {
        String v = value.trim();
        while (v.endsWith("/") && v.length() > 1) {
            v = v.substring(0, v.length() - 1);
        }
        return v;
    }
}
