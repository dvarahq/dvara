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
package com.dvarahq.a2a.core.delegation.verify;

import java.time.Duration;
import java.util.Objects;

/**
 * What one verification runs under (design § 6): the workspace the hop is in, and the two bounds of design § 9.
 *
 * <p>The bounds are inputs, not settings: binding them to {@code a2a.delegation.max-chain-depth} and
 * {@code a2a.delegation.max-token-lifetime-seconds} (and a workspace's own values) is set elsewhere.
 *
 * @param workspaceId the workspace the hop is in; keys are looked up there only
 * @param maxBlocks   the longest chain accepted, at least 1
 * @param maxLifetime the longest {@code exp - nbf} accepted on any block, positive
 */
public record VerifyPolicy(String workspaceId, int maxBlocks, Duration maxLifetime) {

    public VerifyPolicy {
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new IllegalArgumentException("workspaceId is required");
        }
        if (maxBlocks < 1) {
            throw new IllegalArgumentException("maxBlocks must be at least 1");
        }
        Objects.requireNonNull(maxLifetime, "maxLifetime");
        if (maxLifetime.isNegative() || maxLifetime.isZero()) {
            throw new IllegalArgumentException("maxLifetime must be positive");
        }
    }
}
