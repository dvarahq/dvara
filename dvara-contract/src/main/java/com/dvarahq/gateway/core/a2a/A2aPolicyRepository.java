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
 * Persistence contract for A2A policies. Every workspace-scoped read filters
 * {@code workspace_id} (no RLS). Implementation: {@code JdbcA2aPolicyRepository}
 * (the licensed persistence module), which also keeps the version history used for rollback.
 */
public interface A2aPolicyRepository {

    Optional<A2aPolicy> findById(String id);

    List<A2aPolicy> findAll();

    List<A2aPolicy> findByWorkspaceId(String workspaceId);

    /**
     * The ACTIVE policies the engine evaluates for a workspace: the workspace's own plus
     * platform-global ({@code workspace_id IS NULL}) policies.
     */
    List<A2aPolicy> findActiveForWorkspace(String workspaceId);

    A2aPolicy save(A2aPolicy policy);

    boolean deleteById(String id);

    /** Version history (newest first), for rollback. */
    List<A2aPolicyVersion> getVersionHistory(String policyId);

    /** A specific historical version, for rollback. */
    Optional<A2aPolicyVersion> getVersion(String policyId, int version);
}