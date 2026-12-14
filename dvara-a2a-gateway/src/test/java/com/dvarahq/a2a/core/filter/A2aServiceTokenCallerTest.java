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

import com.dvarahq.a2a.core.governance.A2aCallerAccess;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.auth.ServiceTokenVerifier;
import com.dvarahq.gateway.core.auth.UserTokenVerifier;
import com.dvarahq.gateway.core.registry.AllowedCallers;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * C-AUTH, tier 1, the A2A plane: a service token is the caller in the workspace it names, held to its scopes;
 * the calling agent it names is the caller's agent for allowed users, with no API key bound to an agent; a token
 * narrowed to some agents ({@code a2a:send:<agent>}) reaches only those, whether it is the caller's or the delegated
 * user's.
 */
class A2aServiceTokenCallerTest {

    private static final String RUNTIME = "eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiJhZ2VudHM6YXctYmFuay0xIn0.c2ln";
    private static final String NARROW = "eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiJuYXJyb3cifQ.c2ln";
    private static final String READER = "eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiJyZWFkZXIifQ.c2ln";
    private static final String BAD = "eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiJiYWQifQ.c2ln";

    private final A2aFilterChain terminal = req -> A2aResponse.builder().httpStatus(200).build();

    private A2aAuthFilter filter() {
        ApiKeyRepository keys = mock(ApiKeyRepository.class);
        when(keys.findByKeyHash(any())).thenReturn(Optional.empty());
        A2aAuthFilter filter = new A2aAuthFilter(keys, mock(com.dvarahq.core.workspace.WorkspaceRepository.class));
        filter.setServiceTokens(token -> switch (token) {
            case RUNTIME -> service(List.of("a2a:send", "a2a:read"), "loan-onboarding");
            case NARROW -> service(List.of("a2a:send:card-limits"), "loan-onboarding");
            case READER -> service(List.of("a2a:read"), null);
            case BAD -> new ServiceTokenVerifier.Refused(ServiceTokenVerifier.INVALID, "another audience");
            default -> new ServiceTokenVerifier.NotService();
        });
        return filter;
    }

    private static ServiceTokenVerifier.Outcome service(List<String> scopes, String agent) {
        return new ServiceTokenVerifier.Service(new ServiceTokenVerifier.ServiceCaller("http://localhost:8090",
                "agents:aw-bank-1", null, "retail-lending", scopes, agent));
    }

    @Test
    void aServiceTokenIsTheCaller_inItsWorkspace_withItsAgent() {
        A2aRequest request = A2aRequest.builder().principal(RUNTIME).targetAgentId("card-limits")
                .operation("message/send").build();
        assertThat(filter().filter(request, terminal).getHttpStatus()).isEqualTo(200);
        assertThat(request.getWorkspaceId()).isEqualTo("retail-lending");
        assertThat(request.getPrincipal()).isEqualTo("service:agents:aw-bank-1");
        assertThat(request.getApiKeyId()).isEqualTo("service:agents:aw-bank-1");
        assertThat(request.getCallingAgent()).isEqualTo("loan-onboarding");

        // The agent is the caller's for an agent's allowed users, with no key bound to it.
        A2aAgent closed = A2aAgent.builder().agentId("card-limits").workspaceId("retail-lending")
                .allowedUsers(new AllowedCallers(null, null, List.of("loan-onboarding"), null)).build();
        assertThat(new A2aCallerAccess(null, null).admit(request, closed)).isEmpty();
        A2aAgent other = A2aAgent.builder().agentId("card-limits").workspaceId("retail-lending")
                .allowedUsers(new AllowedCallers(null, null, List.of("fraud-check"), null)).build();
        assertThat(new A2aCallerAccess(null, null).admit(request, other)).isPresent();
    }

    @Test
    void itsScopesHold_andNarrowOnesNameTheAgents() {
        A2aResponse reader = filter().filter(A2aRequest.builder().principal(READER).targetAgentId("card-limits")
                .operation("message/send").build(), terminal);
        assertThat(reader.getHttpStatus()).isEqualTo(403);
        assertThat(reader.getErrorCode()).isEqualTo("A2A_SCOPE_DENIED");

        assertThat(filter().filter(A2aRequest.builder().principal(NARROW).targetAgentId("card-limits")
                .operation("message/send").build(), terminal).getHttpStatus()).isEqualTo(200);
        A2aResponse elsewhere = filter().filter(A2aRequest.builder().principal(NARROW).targetAgentId("fraud-check")
                .operation("message/send").build(), terminal);
        assertThat(elsewhere.getHttpStatus()).isEqualTo(403);
        assertThat(elsewhere.getErrorCode()).isEqualTo("A2A_SCOPE_DENIED");

        A2aResponse bad = filter().filter(A2aRequest.builder().principal(BAD).targetAgentId("card-limits")
                .operation("message/send").build(), terminal);
        assertThat(bad.getHttpStatus()).isEqualTo(401);
    }

    @Test
    void aDelegatedUsersNarrowScopesNameTheAgentsToo() {
        UserTokenVerifier users = token -> new UserTokenVerifier.Verified(new UserTokenVerifier.VerifiedUser(
                "http://localhost:8090", "u-priya", "priya@bank.example", List.of("lending-officers"),
                "retail-lending", List.of("retail-lending"), List.of("a2a:send:card-limits")));
        A2aCallerAccess access = new A2aCallerAccess(users, null);
        A2aRequest toCards = A2aRequest.builder().workspaceId("retail-lending").delegatedToken("priya-obo")
                .targetAgentId("card-limits").build();
        assertThat(access.admit(toCards, A2aAgent.builder().agentId("card-limits").build())).isEmpty();
        A2aRequest toFraud = A2aRequest.builder().workspaceId("retail-lending").delegatedToken("priya-obo")
                .targetAgentId("fraud-check").build();
        assertThat(access.admit(toFraud, A2aAgent.builder().agentId("fraud-check").build()))
                .hasValueSatisfying(r -> assertThat(r.getErrorCode()).isEqualTo("A2A_SCOPE_DENIED"));
    }
}
