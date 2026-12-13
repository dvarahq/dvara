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
package com.dvarahq.gateway.core.cost;


import java.util.List;
import java.util.Optional;

/**
 * Repository for budget cap configurations.
 *
 * <p>A database, the config bundle or the {@code budget_caps} section of {@code gateway.yaml}
 * supplies the caps; the file's caps are read-only.</p>
 */
public interface BudgetCapRepository {

    BudgetCap save(BudgetCap budgetCap);

    /**
     * Insert a new cap without replacing an existing row with the same id.
     * Database implementations should use an atomic insert with conflict handling.
     */
    default boolean createIfAbsent(BudgetCap budgetCap) {
        if (findById(budgetCap.getId()).isPresent()) return false;
        save(budgetCap);
        return true;
    }

    /**
     * Update only when the persisted version still matches the version the editor opened.
     * Implementations backed by a database should override this with one atomic statement.
     */
    default boolean updateIfVersion(BudgetCap budgetCap, int expectedVersion) {
        var current = findById(budgetCap.getId());
        if (current.isEmpty() || current.get().getVersion() != expectedVersion) return false;
        save(budgetCap);
        return true;
    }

    Optional<BudgetCap> findById(String id);

    List<BudgetCap> findAll();

    List<BudgetCap> findByWorkspaceId(String workspaceId);

    List<BudgetCap> findByApiKeyId(String apiKeyId);

    List<BudgetCap> findEnabledByWorkspaceId(String workspaceId);

    List<BudgetCap> findEnabledByApiKeyId(String apiKeyId);

    /**
     * Enabled platform-global caps ({@code workspace_id IS NULL}). NOT a
     * cross-workspace query — these rows carry no workspace data; they are the
     * platform-wide ceiling. Used by a workspace's own pages to bound a workspace-created
     * cap.
     */
    List<BudgetCap> findEnabledGlobal();

    /**
     * Enabled {@code PLATFORM}-provenance caps for one workspace — the
     * operator-imposed ceiling for that workspace. Workspace-scoped (filters
     * {@code workspace_id = ?}); excludes the workspace's own {@code TENANT}
     * caps.
     */
    List<BudgetCap> findEnabledPlatformByWorkspaceId(String workspaceId);

    /**
     * Every enabled cap scoped to a tag value, workspace and global. The other {@code findEnabled*}
     * lookups never return one, so a tag cap can't be read as a workspace-wide or global cap.
     */
    default List<BudgetCap> findEnabledTagCaps() {
        return List.of();
    }

    boolean deleteById(String id);

    /** One page (newest first), optionally scoped to a workspace (null/blank = all). */
    default List<BudgetCap> findPage(String workspaceId, int limit, int offset) {
        List<BudgetCap> m = workspaceId != null && !workspaceId.isBlank() ? findByWorkspaceId(workspaceId) : findAll();
        int s = Math.min(Math.max(0, offset), m.size());
        int e = Math.min(s + Math.max(0, limit), m.size());
        return m.subList(s, e);
    }

    /** Total matching the same workspace scope as {@link #findPage}. */
    default long countMatching(String workspaceId) {
        return workspaceId != null && !workspaceId.isBlank() ? findByWorkspaceId(workspaceId).size() : findAll().size();
    }
}
