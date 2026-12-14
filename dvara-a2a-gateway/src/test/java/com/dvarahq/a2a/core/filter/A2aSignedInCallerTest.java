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
package com.dvarahq.a2a.core.filter;

import com.dvarahq.a2a.core.upstream.A2aUpstreamOAuth;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aAuthScheme;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.auth.ServiceTokenVerifier;
import com.dvarahq.gateway.core.auth.UserTokenVerifier;
import com.dvarahq.gateway.core.oauth.TokenExchangeAudit;
import com.dvarahq.gateway.core.oauth.UpstreamOAuth;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A caller signed in at the customer's identity provider calls {@code /a2a} with its own token, no API
 * key. The gateway checks the token, takes the caller's workspace from it, and sends that same token on unchanged to an
 * agent AgentRun runs, instead of swapping it at the control plane. An API key's caller is never swapped at the control plane either,
 * and an exchange at any other authorization server is unchanged.
 */
class A2aSignedInCallerTest {

    private static final String PRIYA = "eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiJ1LXByaXlhIn0.c2ln";
    private static final String ELSEWHERE = "eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiJlbHNld2hlcmUifQ.c2ln";
    private static final String NO_WORKSPACE = "eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiJub3dzIn0.c2ln";
    private static final String UNKNOWN = "eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiJ1bmtub3duIn0.c2ln";

    private final A2aFilterChain terminal = req -> A2aResponse.builder().httpStatus(200).build();

    private A2aAuthFilter filter() {
        ApiKeyRepository keys = mock(ApiKeyRepository.class);
        when(keys.findByKeyHash(any())).thenReturn(Optional.empty());
        A2aAuthFilter filter = new A2aAuthFilter(keys, mock(WorkspaceRepository.class));
        filter.setServiceTokens(token -> new ServiceTokenVerifier.NotService());
        filter.setUserTokens(token -> switch (token) {
            case PRIYA -> new UserTokenVerifier.Verified(new UserTokenVerifier.VerifiedUser("https://idp.bank.example",
                    "u-priya", "priya@bank.example", List.of("lending-officers"), "retail-lending",
                    List.of("retail-lending")));
            case NO_WORKSPACE -> new UserTokenVerifier.Verified(new UserTokenVerifier.VerifiedUser(
                    "https://idp.bank.example", "u-nows", null, List.of(), null, List.of()));
            case ELSEWHERE -> new UserTokenVerifier.WrongAudience("https://idp.bank.example", "audience is crm");
            default -> new UserTokenVerifier.NoUser("not a user's token");
        });
        return filter;
    }

    private static A2aRequest send(String credential) {
        return A2aRequest.builder().principal(credential).targetAgentId("card-limits").operation("message/send")
                .build();
    }

    @Test
    void aSignedInUserIsTheCaller_inTheWorkspaceItsTokenNames_andItsTokenActsForIt() {
        A2aRequest request = send(PRIYA);
        assertThat(filter().filter(request, terminal).getHttpStatus()).isEqualTo(200);
        assertThat(request.getWorkspaceId()).isEqualTo("retail-lending");
        assertThat(request.getPrincipal()).isEqualTo("priya@bank.example");
        assertThat(request.getApiKeyId()).isEqualTo("user:u-priya");
        assertThat(request.isCallerSignedIn()).isTrue();
        assertThat(request.getDelegatedToken()).isEqualTo(PRIYA);
    }

    @Test
    void theSameTokenInTheDelegatedHeaderIsAccepted_anotherIsRefused() {
        A2aRequest same = send(PRIYA);
        same.setDelegatedToken(PRIYA);
        assertThat(filter().filter(same, terminal).getHttpStatus()).isEqualTo(200);

        A2aRequest other = send(PRIYA);
        other.setDelegatedToken("someone-elses-token");
        A2aResponse refused = filter().filter(other, terminal);
        assertThat(refused.getHttpStatus()).isEqualTo(400);
        assertThat(refused.getErrorCode()).isEqualTo(A2aAuthFilter.DELEGATED_CONFLICT_CODE);
    }

    @Test
    void aTokenForAnotherAudience_orNamingNoWorkspace_isRefused_andAnUnknownOneIsNoCaller() {
        A2aResponse elsewhere = filter().filter(send(ELSEWHERE), terminal);
        assertThat(elsewhere.getHttpStatus()).isEqualTo(401);
        assertThat(elsewhere.getErrorCode()).isEqualTo("A2A_AUTH_INVALID");

        A2aResponse noWorkspace = filter().filter(send(NO_WORKSPACE), terminal);
        assertThat(noWorkspace.getHttpStatus()).isEqualTo(401);
        assertThat(noWorkspace.getErrorMessage()).contains("no workspace");

        A2aRequest unknown = send(UNKNOWN);
        assertThat(filter().filter(unknown, terminal).getHttpStatus()).isEqualTo(401);
        assertThat(unknown.isCallerSignedIn()).isFalse();
    }

    @Test
    void withNoUserCheckWired_aUserTokenIsNoCaller() {
        ApiKeyRepository keys = mock(ApiKeyRepository.class);
        when(keys.findByKeyHash(any())).thenReturn(Optional.empty());
        A2aAuthFilter bare = new A2aAuthFilter(keys, mock(WorkspaceRepository.class));
        assertThat(bare.filter(send(PRIYA), terminal).getHttpStatus()).isEqualTo(401);
    }

    // --- the credential the hop sends ---

    private static A2aAgent agentExchangingFor(String resource) {
        return A2aAgent.builder().id("row-1").agentId("card-limits").workspaceId("retail-lending")
                .endpointUrl("http://runtime.internal/a2a").authScheme(A2aAuthScheme.HTTP)
                .authMode(A2aAuthMode.DELEGATED)
                .upstreamOAuth(UpstreamOAuth.builder().grant(UpstreamOAuth.TOKEN_EXCHANGE)
                        .tokenUrl("http://control-plane.internal/oauth2/token").clientId("dvara-gw")
                        .clientSecretRef("gw-secret").resource(resource).build())
                .status(A2aAgentStatus.ACTIVE).build();
    }

    /** No token client: any attempt to swap the token is refused, so a passed-on token cannot be one swapped. */
    private static A2aUpstreamOAuth noSwaps() {
        return new A2aUpstreamOAuth(null, mock(SecretProvider.class), null, null);
    }

    @Test
    void anAgentAgentRunRuns_receivesTheSignedInCallersTokenUnchanged() {
        var outcome = noSwaps().delegated(agentExchangingFor("urn:dvara:a2a:retail-lending:card-limits"), PRIYA,
                "user:u-priya", "t-1", null, true);
        assertThat(outcome).isInstanceOf(A2aUpstreamOAuth.Credential.class);
        var credential = (A2aUpstreamOAuth.Credential) outcome;
        assertThat(credential.token()).isEqualTo(PRIYA);
        assertThat(credential.mode()).isEqualTo(TokenExchangeAudit.PASSTHROUGH);
        assertThat(credential.audit()).isNull();
    }

    @Test
    void anApiKeysCaller_isNeverSwappedAtControlPlane() {
        // The setting names no identity provider, so the hop is refused before any token endpoint is asked
        var outcome = noSwaps().delegated(agentExchangingFor("urn:dvara:a2a:retail-lending:card-limits"),
                "obo-token", "k1", "t-1", null, false);
        assertThat(outcome).isInstanceOf(A2aUpstreamOAuth.Refusal.class);
        assertThat(((A2aUpstreamOAuth.Refusal) outcome).status()).isEqualTo(502);
        assertThat(((A2aUpstreamOAuth.Refusal) outcome).code())
                .isEqualTo(A2aUpstreamOAuth.IDENTITY_PROVIDER_REQUIRED_CODE);
    }

    @Test
    void anExchangeAtAnotherAuthorizationServer_isUnchanged_forASignedInCaller() {
        var outcome = noSwaps().delegated(agentExchangingFor("https://crm.example/api"), PRIYA, "user:u-priya",
                "t-1", null, true);
        assertThat(outcome).isInstanceOf(A2aUpstreamOAuth.Refusal.class);
    }
}
