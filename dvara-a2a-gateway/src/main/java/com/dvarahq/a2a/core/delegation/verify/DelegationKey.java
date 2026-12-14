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
package com.dvarahq.a2a.core.delegation.verify;

import java.security.PublicKey;
import java.util.Objects;

/**
 * A public key the resolver found for a block's issuer, and where it came from (design § 7).
 *
 * <p>Only {@link Source#PINNED} and {@link Source#VERIFIED_CARD} are trust sources. A key a card carries for itself
 * ({@link Source#SELF_SIGNED_CARD}) proves nothing about who holds it, so the verifier refuses it at every block
 * (reason {@code unresolved-key}), never only at the root.
 *
 * @param key    the Ed25519 public key
 * @param source where the key came from
 */
public record DelegationKey(PublicKey key, Source source) {

    /** The key sources of design § 7. */
    public enum Source {
        /** Source (1): the operator-pinned key on the agent row ({@code a2a_agents.agent_public_key}). */
        PINNED(true),
        /** Source (2): the agent's card key, when the card's trust state is {@code VERIFIED}. */
        VERIFIED_CARD(true),
        /** A key a {@code SELF_SIGNED} card carries in its own header. Never a source of trust. */
        SELF_SIGNED_CARD(false);

        private final boolean trusted;

        Source(boolean trusted) {
            this.trusted = trusted;
        }

        /** True for the two sources design § 7 trusts. */
        public boolean trusted() {
            return trusted;
        }
    }

    public DelegationKey {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(source, "source");
    }
}
