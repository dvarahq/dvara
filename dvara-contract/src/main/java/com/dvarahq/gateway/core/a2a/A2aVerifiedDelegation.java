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
package com.dvarahq.gateway.core.a2a;

import java.util.List;
import java.util.Objects;

/**
 * The authority a verified delegation chain gives a hop: the leaf block's grants and audience, after
 * every signature, link, window and narrowing check passed (design {@code docs/18_a2a_delegation_crypto_design.md}
 * § 6). The verified-delegation filter stamps it on the {@link A2aRequest}; nothing else makes one, and nothing
 * partial is ever stamped.
 *
 * <p>The hop it is stamped on is already admitted by these grants, so policy, the skill rules and approvals
 * that run later can only narrow it: they can refuse the hop, never allow one the grants do not.
 *
 * @param leafSubject the leaf's {@code sub}: who acts on this authority
 * @param grants      the leaf's {@code authorization_details}
 * @param audience    the leaf's {@code aud}: the target agents the chain may be presented to
 * @param chainDigest {@code BASE64URL(SHA-256(block[0] "\n" … "\n" block[n]))}, for audit only
 * @param depth       the number of blocks
 * @param path        each block's grants, root first: how the authority narrowed
 * @param rootIssuer  the root block's {@code iss}: whose authority the chain started from
 */
public record A2aVerifiedDelegation(String leafSubject, List<Grant> grants, List<String> audience,
                                    String chainDigest, int depth, List<List<Grant>> path, String rootIssuer) {

    public A2aVerifiedDelegation {
        Objects.requireNonNull(leafSubject, "leafSubject");
        grants = List.copyOf(grants);
        audience = List.copyOf(audience);
        path = path.stream().map(List::copyOf).toList();
    }

    /** One RFC 9396 grant: {@code type} is {@code dvara-a2a-skill}, {@code target} and {@code skill} are globs. */
    public record Grant(String type, String target, String skill) {
    }
}
