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
package com.dvarahq.gateway.core.credential;

import java.util.Optional;

/**
 * Resolves a credential a workspace owns, and nothing else.
 *
 * <p>A workspace-owned MCP server or A2A agent names its upstream credential with a
 * {@code credentialRef}. That name used to be resolved install-wide, so a workspace user could type
 * {@code provider.openai.api-key} and have the platform's key sent to a server they registered. A
 * reference on a workspace-owned object is now the {@code secretKey} of one of <em>that workspace's</em>
 * stored credentials, resolved from that credential alone — never a platform credential, another
 * workspace's credential, or a raw vault or property name.
 */
public interface WorkspaceCredentialResolver {

    /**
     * The secret of the credential {@code workspaceId} owns under {@code secretKey}: the ACTIVE row, or
     * an unexpired GRACE row. Empty when the workspace owns none, or the one it owns cannot be read.
     */
    Optional<String> resolveOwned(String workspaceId, String secretKey);

    /** Whether {@code workspaceId} owns an ACTIVE or unexpired GRACE credential under {@code secretKey}. */
    boolean owns(String workspaceId, String secretKey);
}
