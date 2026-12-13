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
package com.dvarahq.gateway.core.auth;

import java.util.List;
import java.util.Optional;

/**
 * Checks a user's token that a caller sent on behalf of a user ({@code X-Dvara-Delegated-Authorization} on
 * A2A and on an MCP API key call), against the issuers the gateway trusts for users: the MCP plane's authorization
 * servers, those the control plane's MCP sign-in settings add, and the ones listed for user tokens
 * ({@code dvara.user-tokens.issuers}). Signature, issuer, expiry and {@code sub} are checked, and the audience:
 * the {@code aud} must name one of the audiences configured for the issuer ({@link UserTokenAudiences}).
 *
 * <p>The MCP plane provides the one implementation. Absent, no user token verifies.
 */
public interface UserTokenVerifier {

    /** What the check found. */
    sealed interface Outcome permits Verified, WrongAudience, NoUser {
    }

    /** A trusted token for one of the issuer's audiences. */
    record Verified(VerifiedUser user) implements Outcome {
    }

    /**
     * A token from a trusted issuer, signed and in date, but issued for another app, or from an issuer with no
     * audience configured. Not a user; a doorway that needs the user refuses with
     * {@link UserTokenAudiences#WRONG_AUDIENCE}.
     */
    record WrongAudience(String issuer, String reason) implements Outcome {
    }

    /** Not a JWT, an untrusted issuer, a bad signature or an expired token: no user. */
    record NoUser(String reason) implements Outcome {
    }

    /** Checks {@code token}. Never throws for a bad token. */
    Outcome check(String token);

    /** The user, or empty for any token that is not {@link Verified}. */
    default Optional<VerifiedUser> verify(String token) {
        return check(token) instanceof Verified v ? Optional.of(v.user()) : Optional.empty();
    }

    /**
     * Who a verified token names. Holds no token.
     *
     * @param groups      the token's groups claim ({@code dvara.mcp-gateway.oauth.groups-claim}); empty for none
     * @param workspaceId the workspace the token names: its issuer's bound workspace, its workspace claim, or
     *                    The control plane's {@code workspace}; null when it names none
     * @param workspaces  the control plane's {@code workspaces} claim: every workspace the user works in; empty for none
     * @param scopes      the token's {@code scope} claim: a token on behalf of the user may narrow what it
     *                    may do ({@code mcp:call:<server>/<tool>}, {@code a2a:send:<agent>}); empty for none
     */
    record VerifiedUser(String issuer, String subject, String email, List<String> groups, String workspaceId,
                        List<String> workspaces, List<String> scopes) {
        public VerifiedUser {
            groups = groups == null ? List.of() : List.copyOf(groups);
            workspaces = workspaces == null ? List.of() : List.copyOf(workspaces);
            scopes = scopes == null ? List.of() : List.copyOf(scopes);
        }

        public VerifiedUser(String issuer, String subject, String email, List<String> groups, String workspaceId,
                            List<String> workspaces) {
            this(issuer, subject, email, groups, workspaceId, workspaces, List.of());
        }

        public VerifiedUser(String issuer, String subject, String email, List<String> groups) {
            this(issuer, subject, email, groups, null, List.of(), List.of());
        }

        /**
         * Whether the token may be used in {@code callerWorkspace}: it names no workspace, or names that one
         * (as its workspace or among the control plane's {@code workspaces}).
         */
        public boolean fitsWorkspace(String callerWorkspace) {
            if (workspaceId == null || callerWorkspace == null) {
                return true;
            }
            return workspaceId.equals(callerWorkspace) || workspaces.contains(callerWorkspace);
        }
    }
}
