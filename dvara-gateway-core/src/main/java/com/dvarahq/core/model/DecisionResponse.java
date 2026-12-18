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
package com.dvarahq.core.model;

import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.Builder;
import lombok.Data;

/**
 * A decision model's answer: the provider's body as it returned it, {@code answers}, {@code usage} and any other
 * field, and the tokens it counted. The gateway never changes an answer.
 */
@Data
@Builder(toBuilder = true)
public class DecisionResponse {

    /** The provider's answer body, unwrapped from any envelope the provider puts around it. */
    private ObjectNode body;

    /** The input tokens the provider counted: what a decision call is billed on. Zero when it reported none. */
    private long inputTokens;

    /** The output tokens the provider counted. Decision models do not bill them. */
    private long outputTokens;

    /** Whether the provider reported its usage. */
    private boolean usageReported;
}
