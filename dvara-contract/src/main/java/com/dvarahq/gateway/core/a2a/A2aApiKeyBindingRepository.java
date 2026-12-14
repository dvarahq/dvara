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
import java.util.Optional;

/**
 * Where API keys' "acts as agent" bindings are kept. PostgreSQL on the control plane
 * ({@code a2a_api_key_agents}); on a gateway, the config bundle, which carries a key's binding on its entry.
 */
public interface A2aApiKeyBindingRepository {

    /** No bindings: for a process with neither a database nor a bundle. */
    A2aApiKeyBindingRepository NONE = new A2aApiKeyBindingRepository() {
        @Override
        public Optional<A2aApiKeyBinding> findByApiKeyId(String apiKeyId) {
            return Optional.empty();
        }

        @Override
        public List<A2aApiKeyBinding> findByWorkspaceId(String workspaceId) {
            return List.of();
        }

        @Override
        public List<A2aApiKeyBinding> findAll() {
            return List.of();
        }

        @Override
        public void save(A2aApiKeyBinding binding) {
            throw new UnsupportedOperationException("API key bindings are not stored on this process");
        }

        @Override
        public boolean deleteByApiKeyId(String apiKeyId) {
            return false;
        }
    };

    Optional<A2aApiKeyBinding> findByApiKeyId(String apiKeyId);

    List<A2aApiKeyBinding> findByWorkspaceId(String workspaceId);

    List<A2aApiKeyBinding> findAll();

    /** Binds the key, replacing any binding it had. */
    void save(A2aApiKeyBinding binding);

    /** Unbinds the key. False when it was not bound. */
    boolean deleteByApiKeyId(String apiKeyId);
}
