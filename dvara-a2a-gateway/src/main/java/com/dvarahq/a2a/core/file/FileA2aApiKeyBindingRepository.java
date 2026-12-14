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

import com.dvarahq.gateway.core.a2a.A2aApiKeyBinding;
import com.dvarahq.gateway.core.a2a.A2aApiKeyBindingRepository;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** The API-key bindings of a gateway that runs alone, from {@code gateway.yaml}: one agent per key. */
public class FileA2aApiKeyBindingRepository implements A2aApiKeyBindingRepository {

    private final Map<String, A2aApiKeyBinding> byKey = new ConcurrentHashMap<>();

    public FileA2aApiKeyBindingRepository(List<A2aApiKeyBinding> bindings) {
        bindings.forEach(b -> byKey.put(b.apiKeyId(), b));
    }

    @Override
    public Optional<A2aApiKeyBinding> findByApiKeyId(String apiKeyId) {
        return apiKeyId == null ? Optional.empty() : Optional.ofNullable(byKey.get(apiKeyId));
    }

    @Override
    public List<A2aApiKeyBinding> findByWorkspaceId(String workspaceId) {
        return findAll().stream().filter(b -> Objects.equals(workspaceId, b.workspaceId())).toList();
    }

    @Override
    public List<A2aApiKeyBinding> findAll() {
        return byKey.values().stream().sorted(Comparator.comparing(A2aApiKeyBinding::apiKeyId)).toList();
    }

    @Override
    public void save(A2aApiKeyBinding binding) {
        byKey.put(binding.apiKeyId(), binding);
    }

    @Override
    public boolean deleteByApiKeyId(String apiKeyId) {
        return apiKeyId != null && byKey.remove(apiKeyId) != null;
    }
}
