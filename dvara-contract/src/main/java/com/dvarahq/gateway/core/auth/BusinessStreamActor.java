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
package com.dvarahq.gateway.core.auth;

import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Who a business task call acts for, as the business task check answered: the workspace, the actor, the agent and the
 * task, and for a stream its lease and whether that lease is still current.
 *
 * <p>A plain record, so the MCP and A2A requests that carry it hold no client code (3.1 step 4). It was
 * {@code BusinessTaskCheckClient.Actor} until then.
 */
public record BusinessStreamActor(String workspaceId, String actorId, UUID agentId, UUID taskId,
                                  UUID streamLeaseId, BooleanSupplier streamCurrent) {

    public BusinessStreamActor(String workspaceId, String actorId, UUID agentId, UUID taskId) {
        this(workspaceId, actorId, agentId, taskId, null, null);
    }
}
