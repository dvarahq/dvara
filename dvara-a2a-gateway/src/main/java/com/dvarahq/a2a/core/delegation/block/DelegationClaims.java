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

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The claims of a delegation block, the closed sets of design § 2 (claim names {@code ver: 2}).
 *
 * <p>Every instance is a valid claim set of one version. {@code ver} is 1 or 2; {@code iss}, {@code sub} and each
 * {@code aud} entry are in one of the § 7.1 forms; {@code aud} is non-empty with no entry twice; there is at least one
 * grant; {@code nbf} and {@code exp} are whole seconds, not negative, with {@code exp} after {@code nbf}; {@code pdig},
 * when present, is the base64url of a SHA-256 digest; {@code jti} is not empty. A {@code ver: 2} block also names the
 * workspace it was issued for ({@code workspace}, a non-empty string); a {@code ver: 1} block never does. Anything else
 * is refused with reason {@code malformed}.
 *
 * <p>What this type does not check needs keys, time, the hop or the parent block, and is the verifier's:
 * the signature, {@code nbf <= now <= exp}, the lifetime ceiling, the workspace against the hop's, linkage to the
 * parent and the ⊆ checks.
 *
 * @param version              {@code ver}, {@value #VERSION} or {@value #VERSION_2}
 * @param issuer               {@code iss}, the delegator
 * @param subject              {@code sub}, the delegatee
 * @param audience             {@code aud}, the target agents, in the signer's order
 * @param authorizationDetails {@code authorization_details}, the grants, in the signer's order
 * @param notBefore            {@code nbf}
 * @param expiresAt            {@code exp}
 * @param parentDigest         {@code pdig}, {@code null} on the root only
 * @param jti                  {@code jti}, the block id
 * @param workspace            {@code workspace}, the workspace the block may be used in; {@code null} exactly when
 *                             {@code ver} is 1
 */
public record DelegationClaims(int version, String issuer, String subject, List<String> audience,
                               List<DelegationGrant> authorizationDetails, Instant notBefore, Instant expiresAt,
                               String parentDigest, String jti, String workspace) {

    /** The first format version. A new claim needs a new version (design § 2). */
    public static final int VERSION = 1;
    /** The version that binds a block to a workspace: the v1 claims plus {@code workspace}. */
    public static final int VERSION_2 = 2;

    public DelegationClaims {
        if (version != VERSION && version != VERSION_2) {
            throw DelegationFormatException.malformed("ver is " + version + ", not " + VERSION + " or " + VERSION_2);
        }
        if (version == VERSION && workspace != null) {
            throw DelegationFormatException.malformed("workspace is a ver 2 claim; a ver 1 block may not carry it");
        }
        if (version == VERSION_2 && (workspace == null || workspace.isEmpty())) {
            throw DelegationFormatException.malformed("a ver 2 block names its workspace");
        }
        DelegationIdentifier.of(issuer, "iss");
        DelegationIdentifier.of(subject, "sub");
        if (audience == null || audience.isEmpty()) {
            throw DelegationFormatException.malformed("aud is empty");
        }
        Set<String> seen = new HashSet<>();
        for (String entry : audience) {
            DelegationIdentifier.of(entry, "aud");
            if (!seen.add(entry)) {
                throw DelegationFormatException.malformed("aud names an agent twice");
            }
        }
        audience = List.copyOf(audience);
        if (authorizationDetails == null || authorizationDetails.isEmpty()) {
            throw DelegationFormatException.malformed("authorization_details is empty");
        }
        // List.of(...).contains(null) throws, so look for a null by hand.
        if (authorizationDetails.stream().anyMatch(java.util.Objects::isNull)) {
            throw DelegationFormatException.malformed("authorization_details has an empty grant");
        }
        authorizationDetails = List.copyOf(authorizationDetails);
        requireNumericDate(notBefore, "nbf");
        requireNumericDate(expiresAt, "exp");
        if (!expiresAt.isAfter(notBefore)) {
            throw DelegationFormatException.malformed("exp is not after nbf");
        }
        if (parentDigest != null) {
            DelegationCodec.requireDigest(parentDigest, "pdig");
        }
        if (jti == null || jti.isEmpty()) {
            throw DelegationFormatException.malformed("jti is empty");
        }
    }

    /** A {@code ver: 1} claim set, which names no workspace. */
    public DelegationClaims(int version, String issuer, String subject, List<String> audience,
                            List<DelegationGrant> authorizationDetails, Instant notBefore, Instant expiresAt,
                            String parentDigest, String jti) {
        this(version, issuer, subject, audience, authorizationDetails, notBefore, expiresAt, parentDigest, jti, null);
    }

    /** True for the root block, the only one with no {@code pdig}. */
    public boolean isRoot() {
        return parentDigest == null;
    }

    private static void requireNumericDate(Instant instant, String claim) {
        if (instant == null) {
            throw DelegationFormatException.malformed(claim + " is missing");
        }
        // JOSE NumericDate in whole seconds (design § 2), never before the epoch.
        if (instant.getNano() != 0 || instant.getEpochSecond() < 0) {
            throw DelegationFormatException.malformed(claim + " is not a whole, non-negative number of seconds");
        }
    }
}
