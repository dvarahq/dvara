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

import java.util.Optional;

/**
 * The verifier's one port: the public key of a block's issuer (design § 7, § 7.1).
 *
 * <p>The issuer is an identifier in one of the § 7.1 forms. An implementation maps it to an agent row in the
 * workspace (a registry id by {@code a2a_agents.agent_id}, a SPIFFE or WIMSE ID by
 * {@code a2a_agents.workload_identity}), takes the key from that row, and returns it only when {@code kid} names it.
 * The identifier chooses the row; it never supplies a key. Empty when there is no row, no key, or the {@code kid} does
 * not match.
 */
@FunctionalInterface
public interface DelegationKeyResolver {

    /**
     * @param kid         the block header's {@code kid}
     * @param issuer      the block's {@code iss}, exactly as written
     * @param workspaceId the workspace the hop is in
     */
    Optional<DelegationKey> resolve(String kid, String issuer, String workspaceId);
}
