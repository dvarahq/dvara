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
package com.dvarahq.gateway.core.workspace.settings;

import java.util.List;
import java.util.Optional;

/**
 * The typed store behind a workspace's cost ceilings and priority tier.
 *
 * <p><b>Implementations share a table with the rate-limit store and must write only their own
 * columns.</b> {@code workspace_limits} carries the two rate limits as well, and those are read
 * through a separate, narrower repository — so a save here that rebuilt the whole row would clear a
 * workspace's rate limits as a side effect of changing its priority tier. Read-modify-write, or a
 * column-listed UPDATE; never a blind upsert of the full row.
 */
public interface WorkspaceCostLimitsRepository {

    /** Empty when the workspace has set no ceiling — inherit the install-wide values. */
    Optional<WorkspaceCostLimits> findByWorkspaceId(String workspaceId);

    List<WorkspaceCostLimits> findAll();

    /**
     * Upsert. A fully-unset object clears these six columns; it does not delete the row, because the
     * row may still carry rate limits this type cannot see.
     */
    WorkspaceCostLimits save(WorkspaceCostLimits limits);
}
