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

/**
 * The typed store behind the workspace governance lists that were comma-separated strings.
 *
 * <p>Read on the request path by the two approval gates and the IP access control, so
 * {@link #valuesOf} returns the plain strings the callers already work with — the point of the move is
 * that they are stored validated and individually, not that every caller changes shape.
 *
 * <p><b>Implementations share a table with the content-rule store</b> and must confine themselves to
 * the six kinds named here; the two content kinds belong to a caller that has no vocabulary for these.
 * Every method is kind-scoped, so that confinement costs nothing but must be honoured by
 * {@link #findByWorkspaceId}, which is the one method that could otherwise return a row it cannot name.
 */
public interface GovernanceRuleRepository {

    /** The entries of one list for one workspace, in insertion order. Empty when none are set. */
    List<String> valuesOf(String workspaceId, GovernanceRule.Kind kind);

    /** Every governance rule for a workspace, for the control plane and the config-bundle materializer. */
    List<GovernanceRule> findByWorkspaceId(String workspaceId);

    /**
     * Replaces one list wholesale.
     *
     * <p>Replace rather than merge, for the reason the PII patterns give: a merge makes deletion
     * inexpressible, which is the read-modify-write problem these tables exist to remove reintroduced
     * one level down.
     */
    void replace(String workspaceId, GovernanceRule.Kind kind, List<String> values);
}
