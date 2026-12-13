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

import com.dvarahq.core.secret.SecretProvider;

import java.util.Optional;

/**
 * The one rule for resolving an MCP server's or A2A agent's {@code credentialRef}.
 *
 * <p>Every place that resolves one calls this, so the rule cannot differ between the request path,
 * streaming, task operations and tool sync.
 */
public final class CredentialReferences {

    private CredentialReferences() {
    }

    /**
     * @param ownerWorkspaceId the workspace that owns the server or agent; {@code null} for a
     *                         platform-owned one, which only a platform operator can configure
     * @param reference        the stored {@code credentialRef}
     * @param platform         the install-wide secret chain, used only for a platform-owned object
     * @param owned            the owned-credential resolver; {@code null} when this build has none
     * @return the secret, or empty when nothing may be resolved
     */
    public static Optional<String> resolve(String ownerWorkspaceId, String reference,
                                           SecretProvider platform, WorkspaceCredentialResolver owned) {
        if (reference == null || reference.isBlank()) {
            return Optional.empty();
        }
        if (ownerWorkspaceId != null && !ownerWorkspaceId.isBlank()) {
            // A workspace-owned object names one of its own credentials. With no resolver there is no
            // way to honour that, and falling back to the install-wide chain is the leak itself.
            return owned == null ? Optional.empty() : owned.resolveOwned(ownerWorkspaceId, reference.trim());
        }
        return platform == null ? Optional.empty() : platform.getSecret(reference.trim());
    }

    /**
     * The save-time refusal for a reference a workspace does not own, or {@code null} when it is fine.
     * A blank reference is fine: it means "no stored credential".
     */
    public static String rejectUnowned(String workspaceId, String reference, WorkspaceCredentialResolver owned) {
        if (reference == null || reference.isBlank() || workspaceId == null || workspaceId.isBlank()) {
            return null;
        }
        if (owned != null && owned.owns(workspaceId, reference.trim())) {
            return null;
        }
        return "Credential reference '" + reference.trim() + "' does not name one of this workspace's "
                + "credentials. Add a credential under that secret key on the Credentials page first, "
                + "then reference its secret key here.";
    }
}
