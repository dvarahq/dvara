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
package com.dvarahq.gateway.core.apikey;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Whether the on-behalf-of token in {@code X-Dvara-Delegated-Authorization} may be sent to an upstream MCP server or
 * a peer agent.
 *
 * <p>A server or agent set to pass the delegated token through sends it upstream as a bearer token. The
 * gateway refused the header when it held the very credential the caller signed in with. Any other DVARA credential
 * in it (a second API key, a key from another workspace, a personal access token) was still sent upstream. Now both
 * are refused.
 *
 * <p>A DVARA credential is recognised by its shape only: an API key is {@code gw_} and 40 hex characters, a personal
 * access token starts {@code dvara_pat_}. Nothing is looked up, so the check adds no store read, and a key that is
 * revoked or unknown is refused all the same. The value is never logged, returned or recorded.
 */
public final class DelegatedCredential {

    /** The delegated token is the credential the caller presented to the gateway. */
    public static final String PASSTHROUGH = "passthrough";

    /** The delegated token is some other DVARA API key or personal access token. */
    public static final String DVARA_CREDENTIAL = "dvara_credential";

    private static final Pattern API_KEY = Pattern.compile("gw_[0-9a-fA-F]{40}");
    private static final String PERSONAL_ACCESS_TOKEN_PREFIX = "dvara_pat_";

    private DelegatedCredential() {
    }

    /**
     * Why the delegated token must not be sent upstream, or empty when it may be.
     *
     * @param presented the credential the caller authenticated with (API key or OAuth access token), may be null
     * @param delegated the delegated token, with or without a {@code Bearer} scheme, may be null
     * @return {@link #PASSTHROUGH}, {@link #DVARA_CREDENTIAL}, or empty
     */
    public static Optional<String> refusalReason(String presented, String delegated) {
        String token = bare(delegated);
        if (token == null) {
            return Optional.empty();
        }
        String own = bare(presented);
        if (own != null && own.equals(token)) {
            return Optional.of(PASSTHROUGH);
        }
        return isDvaraCredential(token) ? Optional.of(DVARA_CREDENTIAL) : Optional.empty();
    }

    /** Whether a value has the shape of a DVARA API key or personal access token. */
    public static boolean isDvaraCredential(String value) {
        String token = bare(value);
        return token != null
                && (API_KEY.matcher(token).matches() || token.startsWith(PERSONAL_ACCESS_TOKEN_PREFIX));
    }

    /** The token without surrounding blanks or a {@code Bearer} scheme (any case); null when blank. */
    private static String bare(String value) {
        if (value == null) {
            return null;
        }
        String token = value.strip();
        if (token.length() > 7 && token.substring(0, 7).toLowerCase(Locale.ROOT).equals("bearer ")) {
            token = token.substring(7).strip();
        }
        return token.isEmpty() ? null : token;
    }
}
