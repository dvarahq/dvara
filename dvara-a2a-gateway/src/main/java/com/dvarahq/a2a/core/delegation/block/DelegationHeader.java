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

/**
 * The JOSE header of a delegation block (design § 2): exactly {@code alg} {@value #ALG}, {@code typ} {@value #TYP}
 * and a {@code kid}. {@code alg} and {@code typ} are fixed, so only the key id varies.
 *
 * <p>{@code typ} is what keeps an Agent Card signature, also an Ed25519 JWS and often by the same key, from being
 * offered as a delegation block.
 */
public record DelegationHeader(String keyId) {

    /** The only signature algorithm (Ed25519, RFC 8037). */
    public static final String ALG = "EdDSA";
    /** The only type (RFC 8725 explicit typing). */
    public static final String TYP = "dvara-deleg+jwt";

    public DelegationHeader {
        if (keyId == null || keyId.isEmpty()) {
            throw DelegationFormatException.malformed("kid is empty");
        }
    }
}
