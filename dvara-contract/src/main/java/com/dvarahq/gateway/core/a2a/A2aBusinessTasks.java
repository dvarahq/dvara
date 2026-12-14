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

import com.dvarahq.gateway.core.auth.BusinessStreamActor;

import java.util.Optional;

/**
 * The business task check for A2A agents that serve business tasks: which agents it protects, the actor a
 * protected call is made for, and the peer task id kept for a later resubscribe. Without one, no agent is protected.
 * The paid gateway's {@code A2aBusinessTaskAuthorizer} implements it.
 */
public interface A2aBusinessTasks {

    /** True when calls to {@code agentId} need a business task grant. */
    boolean protects(String agentId);

    /** The actor the protected call is made for; empty when the check refuses it. */
    Optional<BusinessStreamActor> authorize(A2aRequest request);

    /** Keeps the peer's task id for the request's business task, so a resubscribe can be checked; false if not kept. */
    boolean remember(A2aRequest request, String peerTaskId);
}
