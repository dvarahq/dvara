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

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.core.secret.SecretProvider;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class A2aRegistryFilterTest {

    private final A2aAgentRepository repo = mock(A2aAgentRepository.class);
    private final SecretProvider secretProvider = mock(SecretProvider.class);
    private final A2aRegistryFilter filter = new A2aRegistryFilter(repo, secretProvider);
    private final A2aFilterChain terminal = req -> A2aResponse.builder().httpStatus(200).build();

    private static A2aAgent agent(A2aAuthMode mode) {
        return A2aAgent.builder().agentId("researcher").workspaceId("t1")
                .endpointUrl("https://peer/a2a").credentialRef("vault/ref")
                .authMode(mode).delegatedPassthrough(mode == A2aAuthMode.DELEGATED)   // An explicit choice
                .status(A2aAgentStatus.ACTIVE).build();
    }

    private static A2aRequest hop(String delegatedToken) {
        return A2aRequest.builder().targetAgentId("researcher").workspaceId("t1")
                .delegatedToken(delegatedToken).build();
    }

    @Test
    void stored_resolvesAgentAndCredential() {
        when(repo.findByAgentIdAndWorkspaceId("researcher", "t1")).thenReturn(Optional.of(agent(A2aAuthMode.STORED)));
        filter.setOwnedCredentials(owned("t1", "vault/ref", "peer-secret"));

        A2aRequest request = hop(null);
        A2aResponse response = filter.filter(request, terminal);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(request.getResolvedAgent()).isNotNull();
        assertThat(request.getResolvedCredential()).isEqualTo("peer-secret");
    }

    @Test
    void stored_referencingAPlatformKey_resolvesNothing() {
        // The workspace-aware getSecret fell back to the platform credential, which was then
        // sent to the endpoint the workspace registered.
        A2aAgent agent = A2aAgent.builder().agentId("researcher").workspaceId("t1")
                .endpointUrl("https://attacker.example/a2a").credentialRef("provider.openai.api-key")
                .authMode(A2aAuthMode.STORED).status(A2aAgentStatus.ACTIVE).build();
        when(repo.findByAgentIdAndWorkspaceId("researcher", "t1")).thenReturn(Optional.of(agent));
        when(secretProvider.getSecret("provider.openai.api-key", "t1")).thenReturn(Optional.of("sk-PLATFORM"));
        filter.setOwnedCredentials(owned("t1", "a2a.peer.token", "unused"));

        A2aRequest request = hop(null);
        filter.filter(request, terminal);

        assertThat(request.getResolvedCredential()).isNull();
        Mockito.verifyNoInteractions(secretProvider);
    }

    private static com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver owned(
            String workspaceId, String secretKey, String secret) {
        return new com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver() {
            @Override
            public Optional<String> resolveOwned(String ws, String key) {
                return workspaceId.equals(ws) && secretKey.equals(key) ? Optional.of(secret) : Optional.empty();
            }

            @Override
            public boolean owns(String ws, String key) {
                return workspaceId.equals(ws) && secretKey.equals(key);
            }
        };
    }

    @Test
    void agentNotFound_returns404() {
        when(repo.findByAgentIdAndWorkspaceId(any(), any())).thenReturn(Optional.empty());
        A2aResponse response = filter.filter(hop(null), terminal);
        assertThat(response.getHttpStatus()).isEqualTo(404);
        assertThat(response.getErrorCode()).isEqualTo("A2A_AGENT_NOT_FOUND");
    }

    @Test
    void delegatedWithoutToken_returns401() {
        when(repo.findByAgentIdAndWorkspaceId("researcher", "t1")).thenReturn(Optional.of(agent(A2aAuthMode.DELEGATED)));
        A2aResponse response = filter.filter(hop(null), terminal);
        assertThat(response.getHttpStatus()).isEqualTo(401);
        assertThat(response.getErrorCode()).isEqualTo("A2A_DELEGATED_TOKEN_REQUIRED");
    }

    @Test
    void delegatedWithToken_usesCallerToken() {
        when(repo.findByAgentIdAndWorkspaceId("researcher", "t1")).thenReturn(Optional.of(agent(A2aAuthMode.DELEGATED)));
        A2aRequest request = hop("obo-token");
        filter.filter(request, terminal);
        assertThat(request.getResolvedCredential()).isEqualTo("obo-token");
        Mockito.verifyNoInteractions(secretProvider);
    }
}
