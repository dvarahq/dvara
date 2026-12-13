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
package com.dvarahq.gateway.security;

import java.util.List;

/**
 * The JWT claims that name who is acting: the user's display name, the workspace, and the claims copied as
 * attributes. {@link #DEFAULT} is what a gateway reads when nothing else names them; a control plane can read them
 * from its own OIDC settings.
 *
 * @param nameClaim       the claim holding the user's display name
 * @param workspaceClaim  the claim holding the workspace id
 * @param attributeClaims the claims copied into the caller's attributes, in this order
 */
public record IdentityClaims(String nameClaim, String workspaceClaim, List<String> attributeClaims) {

    /** The defaults: {@code name}, {@code workspace_id}, and no attribute claims. */
    public static final IdentityClaims DEFAULT = new IdentityClaims("name", "workspace_id", List.of());

    public IdentityClaims {
        attributeClaims = attributeClaims == null ? List.of() : List.copyOf(attributeClaims);
    }
}
