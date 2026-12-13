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

import java.util.Optional;

/**
 * Reads who a signed-in principal is, for principal types this module cannot see.
 *
 * <p>{@code SpringSecurityContext} understands a JWT itself. Built-in login, SAML login and personal
 * access tokens authenticate as the control plane's own principal type, which lives in a module this one does
 * not depend on. Without a way to read it, audit events carried no actor and reports recorded
 * {@code generatedBy = "system"} for a person. The application that owns the principal type
 * registers a resolver for it.
 *
 * <p>Return empty for a principal this resolver does not recognise, so the next one can try.
 */
@FunctionalInterface
public interface PrincipalIdentityResolver {

    Optional<Identity> resolve(Object principal);

    /**
     * What an audit record needs about a person.
     *
     * @param userId      stable user id; never an email
     * @param name        display name for the record, typically the email
     * @param workspaceId the workspace the principal is acting in, or null for a platform user
     */
    record Identity(String userId, String name, String workspaceId) {
    }
}
