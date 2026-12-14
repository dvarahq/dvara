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


import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Where the gateway's Agent Card signing keys are kept: PostgreSQL in the control plane
 * ({@code a2a_card_signing_keys}), the config bundle on a gateway (read only).
 */
public interface A2aCardSigningKeyRepository {

    /** Every key, newest first. */
    List<A2aCardSigningKey> findAll();

    /** The key that signs, if there is one. */
    default Optional<A2aCardSigningKey> active() {
        return findAll().stream().filter(A2aCardSigningKey::isActive).findFirst();
    }

    /** The keys published at {@code now}: the active one and those retired less than 30 days ago, newest first. */
    default List<A2aCardSigningKey> published(Instant now) {
        return findAll().stream().filter(k -> k.publishedAt(now)).toList();
    }

    /**
     * Makes {@code next} the active key and retires the one active before, erasing its private part, in one
     * transaction. The control plane only.
     *
     * @return the key it retired, if there was one
     */
    default Optional<A2aCardSigningKey> rotate(A2aCardSigningKey next, Instant now) {
        throw new UnsupportedOperationException("A2aCardSigningKeyRepository.rotate is not available on a gateway: "
                + "Agent Card signing keys rotate in the control plane.");
    }

    /** No keys: the served card is unsigned. */
    A2aCardSigningKeyRepository NONE = List::of;
}
