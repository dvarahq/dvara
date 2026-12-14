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
package com.dvarahq.a2a.core.file;

import com.dvarahq.a2a.core.A2aCardClearKeys;
import com.dvarahq.gateway.core.a2a.card.A2aCardSigningKey;
import com.dvarahq.gateway.core.a2a.card.A2aCardSigningKeyRepository;
import com.nimbusds.jose.jwk.ECKey;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The Agent Card signing keys of a gateway that runs alone, each read from the file {@code gateway.yaml}
 * names. The keys carry no encrypted private part: this store holds the private key in memory and hands it to the
 * card signing by key id ({@link A2aCardClearKeys}). Keys rotate by editing the file and starting again.
 */
public class FileA2aCardSigningKeyRepository implements A2aCardSigningKeyRepository, A2aCardClearKeys {

    private final List<A2aCardSigningKey> keys;
    private final Map<String, ECKey> privateKeys;

    public FileA2aCardSigningKeyRepository(List<GatewayYamlA2a.FileCardSigningKey> keys) {
        this.keys = keys.stream().map(GatewayYamlA2a.FileCardSigningKey::key).toList();
        this.privateKeys = keys.stream().filter(k -> k.privateKey() != null)
                .collect(Collectors.toUnmodifiableMap(k -> k.key().kid(), GatewayYamlA2a.FileCardSigningKey::privateKey,
                        (a, b) -> a));
    }

    @Override
    public List<A2aCardSigningKey> findAll() {
        return keys;
    }

    @Override
    public Optional<ECKey> privateKey(String kid) {
        return kid == null ? Optional.empty() : Optional.ofNullable(privateKeys.get(kid));
    }

    /** The private keys are never printed. */
    @Override
    public String toString() {
        return "FileA2aCardSigningKeyRepository" + keys.stream().map(A2aCardSigningKey::kid).toList();
    }
}
