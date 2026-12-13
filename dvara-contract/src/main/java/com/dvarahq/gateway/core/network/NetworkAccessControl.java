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
package com.dvarahq.gateway.core.network;

/**
 * Evaluates whether a client IP is allowed to access the gateway.
 *
 * <p>Default: passthrough (always allows), registered by the common auto-configuration when no
 * other implementation is present. The allowlist/denylist implementation, with global and per-workspace
 * rules, is {@code DefaultNetworkAccessControl} in {@code dvara-security}, registered when
 * {@code dvara.llm-gateway.ip-access.enabled=true}. Neither depends on a licence.</p>
 */
public interface NetworkAccessControl {

    /**
     * Evaluate whether the given client IP is allowed for the specified workspace.
     *
     * @param clientIp the client's IP address
     * @param workspaceId the workspace ID (may be null if workspace cannot be resolved)
     * @return the access decision
     */
    IpAccessDecision evaluate(String clientIp, String workspaceId);
}