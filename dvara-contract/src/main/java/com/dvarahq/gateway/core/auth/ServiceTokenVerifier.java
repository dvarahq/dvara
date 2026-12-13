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

/**
 * Checks a bearer token that a program presents as the CALLER on {@code /v1},
 * {@code /mcp} or {@code /a2a}, in place of an API key: a short-lived service token.
 *
 * <ul>
 *   <li><b>the control plane's</b>: from an issuer listed in {@code dvara.user-tokens.issuers} with
 *       {@code service-tokens: true}, {@code dvara_principal: service}, {@code sub} {@code agents:<runtimeId>}, the
 *       workspace in {@code workspace}, the scopes in {@code scope}, the calling agent in {@code dvara_agent_caller}
 *.</li>
 *   <li><b>An identity provider's client</b>: from an issuer with {@code service-clients}, a client-credentials
 *       token of a listed client; the workspace, scopes and agent come from that entry.</li>
 * </ul>
 * Signature, issuer, expiry and audience are checked as for a user token ({@link UserTokenVerifier},
 * {@link UserTokenAudiences}). Revocation is by short life: the control plane's tokens last at most five minutes.
 *
 * <p>The MCP plane provides the one implementation. Absent, no token is a service caller.
 */
public interface ServiceTokenVerifier {

    /** What the check found. */
    sealed interface Outcome permits Service, NotService, Refused {
    }

    /** A service token: the caller. */
    record Service(ServiceCaller caller) implements Outcome {
    }

    /** Not a service token (an API key, a user's token, an untrusted issuer): another check decides. */
    record NotService() implements Outcome {
    }

    /**
     * A token that claims to be a service token and fails a check that matters (another audience, no workspace).
     * {@code reason} is safe to return.
     */
    record Refused(String code, String reason) implements Outcome {
    }

    /** The code of a refused service token. */
    String INVALID = "SERVICE_TOKEN_INVALID";

    /** Checks {@code token}. Never throws for a bad token. */
    Outcome check(String token);

    /**
     * Who a service token names. Holds no token.
     *
     * @param issuer      the token's {@code iss}
     * @param subject     its {@code sub}: {@code agents:<runtimeId>} for the control plane's, the client's for an IdP's
     * @param clientId    the client it was issued to ({@code azp}, {@code client_id}); null for none
     * @param workspaceId the one workspace it acts in
     * @param scopes      what it may do, named as an API key's scopes are, plus the narrow
     *                    {@code mcp:call:<server>/<tool>} and {@code a2a:send:<agent>}
     * @param agentId     the calling agent; null for none
     * @param controlPlaneIssued true only for the {@code dvara_principal=service} branch issued by the control plane;
     *                    false for an identity provider's configured service client
     */
    record ServiceCaller(String issuer, String subject, String clientId, String workspaceId, List<String> scopes,
                         String agentId, boolean controlPlaneIssued) {
        public ServiceCaller {
            scopes = scopes == null ? List.of() : List.copyOf(scopes);
        }

        public ServiceCaller(String issuer, String subject, String clientId, String workspaceId, List<String> scopes,
                             String agentId) {
            this(issuer, subject, clientId, workspaceId, scopes, agentId, false);
        }

        /** The name it is audited by: {@code service:<sub>}, e.g. {@code service:agents:aw-bank-1}. */
        public String principal() {
            return "service:" + subject;
        }
    }
}
