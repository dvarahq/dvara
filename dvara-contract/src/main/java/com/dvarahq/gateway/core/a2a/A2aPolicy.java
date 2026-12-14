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

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.Comparator;

/**
 * An A2A policy — a named, versioned, workspace-scoped set of rules (in the {@code dsl}
 * field) governing which source agent may invoke which skill on which target agent. The A2A
 * analogue of {@code Policy}; evaluated by {@code DefaultA2aPolicyEngine}. A {@code null}
 * {@code workspaceId} is a platform-global policy applying to all workspaces.
 *
 * <p>The order of policies does not change a decision: inside one policy the first matching rule decides,
 * and across policies a DENY in any policy wins. {@link #DISPLAY_ORDER} is only how they are listed, so that the
 * config bundle and the database read list them the same way.</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class A2aPolicy {

    /**
     * Platform policies first, then by creation time, then by id, so that ties have a defined order. The
     * same order as {@code JdbcA2aPolicyRepository.findActiveForWorkspace}.
     */
    public static final Comparator<A2aPolicy> DISPLAY_ORDER = Comparator
            .comparing((A2aPolicy p) -> p.getWorkspaceId() != null)
            .thenComparing(A2aPolicy::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(A2aPolicy::getId, Comparator.nullsLast(Comparator.naturalOrder()));

    private String id;
    private String workspaceId;
    private String name;
    private String description;

    /** YAML rules DSL: {@code rules: [{match: {source,target,skill}, effect, reason}]}. */
    private String dsl;

    private A2aPolicyStatus status;
    private int version;
    private Instant createdAt;
    private Instant updatedAt;
}