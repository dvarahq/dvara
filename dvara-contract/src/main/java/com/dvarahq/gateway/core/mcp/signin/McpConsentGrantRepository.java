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
package com.dvarahq.gateway.core.mcp.signin;

import java.util.List;
import java.util.Optional;

/**
 * Consent grants: written by the control plane's consent page, read on a gateway from the config bundle (section
 * {@code mg}). One grant per workspace, issuer, user and client.
 */
public interface McpConsentGrantRepository {

    McpConsentGrantRepository NONE = new McpConsentGrantRepository() {
        @Override
        public Optional<McpConsentGrant> find(String workspaceId, String issuer, String userKey, String clientId) {
            return Optional.empty();
        }

        @Override
        public Optional<McpConsentGrant> findById(String id) {
            return Optional.empty();
        }

        @Override
        public List<McpConsentGrant> findAll() {
            return List.of();
        }

        @Override
        public McpConsentGrant save(McpConsentGrant grant) {
            throw new UnsupportedOperationException("Consent grants are not kept on this process");
        }

        @Override
        public boolean delete(String id) {
            throw new UnsupportedOperationException("Consent grants are not kept on this process");
        }
    };

    Optional<McpConsentGrant> find(String workspaceId, String issuer, String userKey, String clientId);

    Optional<McpConsentGrant> findById(String id);

    List<McpConsentGrant> findAll();

    default List<McpConsentGrant> findByWorkspace(String workspaceId) {
        return findAll().stream().filter(g -> g.workspaceId().equals(workspaceId)).toList();
    }

    default List<McpConsentGrant> findByUser(String issuer, String userKey) {
        return findAll().stream().filter(g -> g.issuer().equals(issuer) && g.userKey().equals(userKey)).toList();
    }

    /** Inserts the grant, or replaces the one for the same workspace, issuer, user and client. */
    McpConsentGrant save(McpConsentGrant grant);

    boolean delete(String id);
}
