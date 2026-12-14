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

/**
 * Trust signal for a discovered A2A Agent Card. A2A v1.0 ships JWS-signed Agent Cards; DVARA
 * verifies the signature at discovery and surfaces one of these states on the card response, the
 * {@code a2a_agents} registry row, and the {@code A2A_CARD_DISCOVERED} audit event. The
 * {@link #VERIFIED} state's key is the trust root the delegation chain sources.
 *
 * <p>Enforcement is fail-soft by default (serve + mark). While a key is pinned for the agent, any card that is not
 * {@link #VERIFIED} — {@link #INVALID}, and {@link #UNSIGNED} (a downgrade) and {@link #SELF_SIGNED} — is
 * rejected with {@code A2A_CARD_SIGNATURE_INVALID} (502), as is any non-{@link #VERIFIED} card when
 * {@code a2a.discovery.require-signed-cards} is set (install-wide).</p>
 */
public enum A2aCardTrustState {

    /** Signature is valid against the operator-pinned {@code A2aAgent.agentPublicKey}. Highest trust. */
    VERIFIED,

    /**
     * Signature is valid, but only against a key the card carries itself (embedded JWK / self-referenced
     * JWKS) — proves key possession + continuity, not an operator-anchored identity. No pinned key was
     * registered to anchor it.
     */
    SELF_SIGNED,

    /** The card carries no signature at all. */
    UNSIGNED,

    /** A signature is present but does not verify against the pinned key. Never trusted. */
    INVALID
}