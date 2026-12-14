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

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;

/**
 * One signed delegation block: an issuer granting a subset of its authority to a subject (design § 2).
 *
 * <p>A block keeps {@link #compact()}, the exact compact-JWS octets it was received or assembled as. The verifier
 * checks the signature over those octets and digests them for {@code pdig}; it never re-encodes the claims (design
 * § 5, the rule). Two blocks are equal when their octets are equal.
 *
 * <p>Immutable. Build one with {@link DelegationCodec#parse(String)} or {@link DelegationCodec#assemble}.
 */
public final class DelegationBlock {

    private final DelegationHeader header;
    private final DelegationClaims claims;
    private final byte[] compact;

    DelegationBlock(DelegationHeader header, DelegationClaims claims, byte[] compact) {
        this.header = header;
        this.claims = claims;
        this.compact = compact.clone();
    }

    public DelegationHeader header() {
        return header;
    }

    public DelegationClaims claims() {
        return claims;
    }

    /** A copy of the exact compact-JWS octets (ASCII). */
    public byte[] compact() {
        return compact.clone();
    }

    /** The compact JWS as a string. */
    public String compactString() {
        return new String(compact, StandardCharsets.US_ASCII);
    }

    public int version() {
        return claims.version();
    }

    public String iss() {
        return claims.issuer();
    }

    public String sub() {
        return claims.subject();
    }

    public List<String> audience() {
        return claims.audience();
    }

    public List<DelegationGrant> authorizationDetails() {
        return claims.authorizationDetails();
    }

    public Instant notBefore() {
        return claims.notBefore();
    }

    public Instant expiresAt() {
        return claims.expiresAt();
    }

    /** {@code pdig}, or {@code null} on the root. */
    public String parentDigest() {
        return claims.parentDigest();
    }

    public String jti() {
        return claims.jti();
    }

    /** {@code workspace}, the workspace a {@code ver: 2} block may be used in; {@code null} on {@code ver: 1}. */
    public String workspace() {
        return claims.workspace();
    }

    public String keyId() {
        return header.keyId();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof DelegationBlock other && Arrays.equals(compact, other.compact);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(compact);
    }

    /** Names the block without its octets, so a log line never carries a usable chain. */
    @Override
    public String toString() {
        return "DelegationBlock[iss=" + iss() + ", sub=" + sub() + ", jti=" + jti() + ", kid=" + keyId() + "]";
    }
}
