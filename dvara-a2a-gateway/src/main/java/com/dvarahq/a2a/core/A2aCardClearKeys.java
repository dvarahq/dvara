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
package com.dvarahq.a2a.core;

import com.nimbusds.jose.jwk.ECKey;
import java.util.Optional;

/**
 * Card signing keys whose private part this gateway already holds in memory, in clear, because it read them
 * from a file at start ({@code gateway.yaml}'s {@code a2a.card_signing_keys}). {@link A2aServedCardSigning} asks here
 * first, by key id. A key it does not find here is decrypted from {@code encryptedPrivateKey} as before.
 *
 * <p>The key is never logged, printed or written anywhere.
 */
@FunctionalInterface
public interface A2aCardClearKeys {

    /** The private key for {@code kid}, or empty when this gateway does not hold it in clear. */
    Optional<ECKey> privateKey(String kid);
}
