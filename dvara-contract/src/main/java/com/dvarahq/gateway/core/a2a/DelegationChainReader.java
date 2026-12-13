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

/**
 * Reads a delegation chain the gateway signed on an A2A hop, for a call on another plane ({@code /mcp},
 * {@code /v1}) that a run's runtime makes with the agent's own token and passes the chain on with.
 *
 * <p>The A2A plane provides it; a gateway without that plane has none, and a chain sent to it is ignored. A chain the
 * reader finds bad, expired, for another workspace or handed to another agent is {@link Invalid}: the call is refused,
 * as on {@code /a2a}. A {@link Valid} chain's {@link A2aDelegationChain#caller() caller} only narrows the call: the
 * plane checks the caller's rights as well as the agent's, never instead of them.
 */
public interface DelegationChainReader {

    /** The header a runtime passes the chain on in, the same one the gateway returns it in on {@code /a2a}. */
    String HEADER = "X-Dvara-Delegation";

    /** The error code of a call refused for its chain, the same on every plane. */
    String INVALID_CODE = "A2A_DELEGATION_CHAIN_INVALID";

    /** What a chain is worth. */
    sealed interface Read permits Ignored, Invalid, Valid {
    }

    /** No chain, or the workspace's delegation mode is off: the call is the agent's alone. */
    record Ignored() implements Read {
    }

    /** A chain the gateway does not accept; {@code reason} is the same word the A2A refusal names. */
    record Invalid(String reason) implements Read {
    }

    /** A chain the gateway signed, for this workspace and agent, not yet expired. */
    record Valid(A2aDelegationChain chain) implements Read {
    }

    /**
     * Reads {@code token}. {@code agentId}, when known, is the agent the call comes from: a chain the gateway handed
     * to another agent is {@code agent_binding}.
     */
    Read read(String token, String workspaceId, String agentId);
}
