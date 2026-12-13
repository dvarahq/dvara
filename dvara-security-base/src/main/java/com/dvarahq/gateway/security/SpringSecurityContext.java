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

import com.dvarahq.core.security.SecurityContext;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.oauth2.jwt.Jwt;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The {@link SecurityContext} implementation backed by Spring Security's
 * {@link SecurityContextHolder}.
 *
 * <p>Identity comes from, in order: a JWT principal (OIDC mode); a registered
 * {@link PrincipalIdentityResolver} (built-in, SAML and PAT sessions, whose principal type this
 * module cannot see); a Spring {@link UserDetails} name; a plain string principal.
 *
 * <p>Built-in login is the default mode, and it matched none of these, so audit events
 * had no {@code actor_user_id} and generated reports said {@code generatedBy = "system"}.
 */
public class SpringSecurityContext implements SecurityContext {

    private final Supplier<IdentityClaims> claims;
    private final Supplier<List<PrincipalIdentityResolver>> resolvers;

    /** The default claims and no resolver: an open gateway's caller from its Spring Security principal. */
    public SpringSecurityContext() {
        this(IdentityClaims.DEFAULT, List::of);
    }

    /**
     * @param resolvers read on every call, so a resolver registered after this bean still applies
     */
    /**
     * @param claims    the claims that name the user, the workspace and the attributes (a control plane reads
     *                  them from its OIDC settings when asked, so a settings change applies at once)
     * @param resolvers the resolvers for a principal that is not a JWT
     */
    public SpringSecurityContext(Supplier<IdentityClaims> claims,
                                 Supplier<List<PrincipalIdentityResolver>> resolvers) {
        this.claims = claims;
        this.resolvers = resolvers;
    }

    public SpringSecurityContext(IdentityClaims claims, Supplier<List<PrincipalIdentityResolver>> resolvers) {
        this(() -> claims, resolvers);
    }

    @Override
    public Optional<String> currentUserId() {
        return jwtFromContext().map(Jwt::getSubject)
                .or(() -> identityFromContext().map(PrincipalIdentityResolver.Identity::userId))
                .or(this::stringPrincipalFromContext);
    }

    @Override
    public Optional<String> currentUserName() {
        return jwtFromContext()
                .map(jwt -> jwt.getClaimAsString(claims.get().nameClaim()))
                .or(() -> identityFromContext().map(PrincipalIdentityResolver.Identity::name))
                .or(this::userDetailsNameFromContext)
                .or(this::stringPrincipalFromContext);
    }

    @Override
    public Set<String> currentRoles() {
        return authFromContext()
                .map(auth -> auth.getAuthorities().stream()
                        .map(GrantedAuthority::getAuthority)
                        .filter(a -> a.startsWith("ROLE_"))
                        .map(a -> a.substring(5))
                        .collect(Collectors.toSet()))
                .orElse(Set.of());
    }

    @Override
    public boolean isAuthenticated() {
        return authFromContext()
                .map(Authentication::isAuthenticated)
                .orElse(false);
    }

    @Override
    public Optional<String> currentWorkspaceId() {
        return jwtFromContext()
                .map(jwt -> jwt.getClaimAsString(claims.get().workspaceClaim()))
                .or(() -> identityFromContext().map(PrincipalIdentityResolver.Identity::workspaceId));
    }

    @Override
    public Map<String, String> currentAttributes() {
        return jwtFromContext()
                .map(jwt -> {
                    List<String> attributeClaims = claims.get().attributeClaims();
                    if (attributeClaims.isEmpty()) {
                        return Map.<String, String>of();
                    }
                    Map<String, String> attrs = new HashMap<>();
                    for (String claim : attributeClaims) {
                        String value = jwt.getClaimAsString(claim);
                        if (value != null) {
                            attrs.put(claim, value);
                        }
                    }
                    return Map.copyOf(attrs);
                })
                .orElse(Map.of());
    }

    private Optional<Authentication> authFromContext() {
        return Optional.ofNullable(SecurityContextHolder.getContext().getAuthentication());
    }

    private Optional<Object> principalFromContext() {
        return authFromContext().map(Authentication::getPrincipal);
    }

    private Optional<Jwt> jwtFromContext() {
        return principalFromContext()
                .filter(Jwt.class::isInstance)
                .map(Jwt.class::cast);
    }

    private Optional<PrincipalIdentityResolver.Identity> identityFromContext() {
        Optional<Object> principal = principalFromContext();
        if (principal.isEmpty()) {
            return Optional.empty();
        }
        for (PrincipalIdentityResolver resolver : resolvers.get()) {
            Optional<PrincipalIdentityResolver.Identity> identity = resolver.resolve(principal.get());
            if (identity.isPresent()) {
                return identity;
            }
        }
        return Optional.empty();
    }

    private Optional<String> userDetailsNameFromContext() {
        return principalFromContext()
                .filter(UserDetails.class::isInstance)
                .map(p -> ((UserDetails) p).getUsername());
    }

    private Optional<String> stringPrincipalFromContext() {
        return principalFromContext()
                .filter(String.class::isInstance)
                .map(String.class::cast);
    }
}
