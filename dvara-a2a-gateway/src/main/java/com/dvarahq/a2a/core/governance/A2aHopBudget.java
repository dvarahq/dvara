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
package com.dvarahq.a2a.core.governance;

import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;

import java.util.Optional;

/**
 * Whether a hop's end user or tag has spent its budget cap. The paid build supplies it (a2a-gateway-paid's
 * A2aTagBudgetFilter); with none, no hop is refused for a tag budget. The streaming doorway asks it, as the chain's
 * filter at 455 does for {@code message:send}.
 */
@FunctionalInterface
public interface A2aHopBudget {

    /** The refusal of a hop whose cap is spent, or empty. */
    Optional<A2aResponse> refusal(A2aRequest request);
}
