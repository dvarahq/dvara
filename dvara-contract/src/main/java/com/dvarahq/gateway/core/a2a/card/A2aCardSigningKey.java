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
package com.dvarahq.gateway.core.a2a.card;

import java.time.Duration;
import java.time.Instant;

/**
 * One key the gateway signs the Agent Cards it serves with. See {@code docs/adr/A2A-SERVED-CARD-SIGNING.md}.
 *
 * <p>Made and kept in the control plane ({@code a2a_card_signing_keys}); every gateway receives it in the signed config bundle
 * (section {@code ck}). The private key is never held in clear outside a process's memory: it is stored, and carried,
 * as {@link #encryptedPrivateKey}, encrypted with {@code dvara.encryption.master-password} (the same encryption as a
 * stored provider credential), and only while the key is {@link Status#ACTIVE}. A retired key keeps its public part,
 * published at {@code /a2a/.well-known/jwks.json} for {@link #PUBLISHED_AFTER_RETIREMENT} so a card signed just before
 * a rotation, or by a pod that has not yet received the new key, still verifies; its private part is erased.
 *
 * @param kid                 the key id, in every signature's protected header
 * @param algorithm           the JWS algorithm, {@code ES256}
 * @param publicJwk           the public key as a JWK (JSON), with {@code kid}, {@code alg} and {@code use: sig}
 * @param encryptedPrivateKey the private key as a JWK (JSON), encrypted; null once the key is retired
 * @param status              {@link Status#ACTIVE} (signs) or {@link Status#RETIRED} (published only)
 * @param createdAt           when it was made
 * @param retiredAt           when a rotation retired it; null while active
 * @param createdBy           who made it; the control plane only, never in the bundle
 */
public record A2aCardSigningKey(String kid, String algorithm, String publicJwk, String encryptedPrivateKey,
                                Status status, Instant createdAt, Instant retiredAt, String createdBy) {

    /** How long a retired key stays published (owner decision, 2026-10-10). */
    public static final Duration PUBLISHED_AFTER_RETIREMENT = Duration.ofDays(30);

    public enum Status { ACTIVE, RETIRED }

    public boolean isActive() {
        return status == Status.ACTIVE;
    }

    /** Whether the public key is in the key set at {@code now}: active, or retired less than 30 days ago. */
    public boolean publishedAt(Instant now) {
        return isActive() || (retiredAt != null && now.isBefore(retiredAt.plus(PUBLISHED_AFTER_RETIREMENT)));
    }

    /** The private key is never printed, even encrypted. */
    @Override
    public String toString() {
        return "A2aCardSigningKey[kid=" + kid + ", algorithm=" + algorithm + ", status=" + status
                + ", createdAt=" + createdAt + ", retiredAt=" + retiredAt + "]";
    }
}
