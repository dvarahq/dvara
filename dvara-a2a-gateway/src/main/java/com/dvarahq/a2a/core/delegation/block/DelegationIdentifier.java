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
package com.dvarahq.a2a.core.delegation.block;

import java.net.URI;
import java.net.URISyntaxException;

/**
 * The three forms an {@code iss}, {@code sub} or {@code aud} entry may take (design § 7.1).
 *
 * <p>The form follows from the text alone, never from a hint in the block. Identifiers are compared as exact,
 * case-sensitive strings with no normalisation, so this class only checks a value; it never rewrites one.
 */
public enum DelegationIdentifier {

    /** No {@code :} in it: an {@code a2a_agents} id in the verifying workspace. */
    REGISTRY_ID,
    /** Starts with {@code spiffe://} and is a valid SPIFFE ID. */
    SPIFFE_ID,
    /** Any other absolute URI with no fragment (a WIMSE workload identifier). */
    WIMSE_URI;

    private static final String SPIFFE_PREFIX = "spiffe://";

    /**
     * The form of {@code value}, or a {@link DelegationFormatException} with reason {@code malformed} when it is in
     * none of the three forms.
     *
     * @param claim the claim name, for the message only
     */
    public static DelegationIdentifier of(String value, String claim) {
        if (value == null || value.isEmpty()) {
            throw DelegationFormatException.malformed(claim + " is empty");
        }
        int colon = value.indexOf(':');
        if (colon < 0) {
            return REGISTRY_ID;
        }
        // Any spiffe scheme, in any case, is held to the SPIFFE rules: "SPIFFE://x/y" or "spiffe:x" is an invalid
        // SPIFFE ID, not a WIMSE URI that happens to look like one.
        if (value.substring(0, colon).equalsIgnoreCase("spiffe")) {
            requireSpiffe(value, claim);
            return SPIFFE_ID;
        }
        requireAbsoluteUriWithoutFragment(value, claim);
        return WIMSE_URI;
    }

    private static void requireSpiffe(String value, String claim) {
        if (!value.startsWith(SPIFFE_PREFIX)) {
            throw DelegationFormatException.malformed(claim + " is not a valid SPIFFE ID");
        }
        String rest = value.substring(SPIFFE_PREFIX.length());
        int slash = rest.indexOf('/');
        // A workload SPIFFE ID has a trust domain and a path; the bare trust-domain id names no workload.
        if (slash <= 0) {
            throw DelegationFormatException.malformed(claim + " is not a valid SPIFFE ID: it needs a trust domain and a path");
        }
        String trustDomain = rest.substring(0, slash);
        for (int i = 0; i < trustDomain.length(); i++) {
            char c = trustDomain.charAt(i);
            // Lower-case letters, digits, '.', '-', '_' only: no upper case, port, user info or percent-encoding.
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '-' || c == '_')) {
                throw DelegationFormatException.malformed(claim + " is not a valid SPIFFE ID: bad trust domain");
            }
        }
        String path = rest.substring(slash + 1);
        // split(-1) keeps empty segments, so "a//b" and a trailing '/' are both caught as an empty segment.
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                throw DelegationFormatException.malformed(claim + " is not a valid SPIFFE ID: bad path segment");
            }
            for (int i = 0; i < segment.length(); i++) {
                char c = segment.charAt(i);
                // Letters, digits, '.', '-', '_' only: no query, fragment or percent-encoding.
                if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                        || c == '.' || c == '-' || c == '_')) {
                    throw DelegationFormatException.malformed(claim + " is not a valid SPIFFE ID: bad path character");
                }
            }
        }
    }

    private static void requireAbsoluteUriWithoutFragment(String value, String claim) {
        URI uri;
        try {
            uri = new URI(value);
        } catch (URISyntaxException e) {
            throw DelegationFormatException.malformed(claim + " is not an absolute URI");
        }
        if (!uri.isAbsolute()) {
            throw DelegationFormatException.malformed(claim + " is not an absolute URI");
        }
        if (uri.getRawFragment() != null || value.indexOf('#') >= 0) {
            throw DelegationFormatException.malformed(claim + " has a fragment");
        }
    }
}
