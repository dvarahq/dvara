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
package com.dvarahq.a2a.core.delegation;

/**
 * Which blocks and issuers of signed delegation chains ({@code DvaraDeleg}) an operator has withdrawn, as the
 * revocation deny-list ({@code /internal/deny-list}) carries them to every gateway.
 *
 * <p>A revocation is a SESSION entry with a prefix ({@link SessionKey#a2aDelegationBlock},
 * {@link SessionKey#a2aDelegationIssuer}), as A2A kills and MCP task cancels are: a gateway that does not know an
 * entry type cannot read the list at all, while an unknown key is only a key it never looks up. Both are keyed by the
 * workspace, because a chain is verified against one workspace's keys.
 *
 * <p>Read from memory on every hop that brought a chain, so a revocation applies from the next poll of the list
 * (5 seconds by default), whatever the config bundle does. A gateway with no control plane has no list: nothing is
 * revoked there, and {@link #NONE} says so.
 */
public interface A2aDelegationRevocations {

    /** True when the block {@code jti} has been revoked in {@code workspaceId}. */
    boolean blockRevoked(String workspaceId, String jti);

    /** True when every block {@code issuer} signed has been revoked in {@code workspaceId}. */
    boolean issuerRevoked(String workspaceId, String issuer);

    /** No list: nothing is revoked. */
    A2aDelegationRevocations NONE = new A2aDelegationRevocations() {
        @Override
        public boolean blockRevoked(String workspaceId, String jti) {
            return false;
        }

        @Override
        public boolean issuerRevoked(String workspaceId, String issuer) {
            return false;
        }
    };

}
