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
package com.dvarahq.mcp.core.auth;

import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.apikey.ApiKeyGenerator;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.apikey.ApiKeyStatus;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.gateway.core.auth.ServiceTokenVerifier;
import com.dvarahq.gateway.core.auth.UserTokenVerifier;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.registry.AllowedCallers;
import com.dvarahq.mcp.core.filter.McpAuditPreFilter;
import com.dvarahq.mcp.core.filter.McpAuthFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Found by the integration stack: tools/list decided a server's allowed users by the API key alone and
 * ignored the delegated user, while tools/call read the user — bundle key + Priya's token listed nothing yet called
 * get_lead. Now one resolution ({@link McpCallerAuthenticator#withDelegatedUser}) serves the listing, the call and the
 * audit: the same answer for Priya (allowed), Meena (not) and no user (not), and MCP_TOOL_INTENT names the user beside
 * the key. A service token caller, its calling agent and narrow tool scopes are decided the same way.
 */
class McpCallerIdentityParityTest {

    private static final String KEY = ApiKeyGenerator.generatePlaintext();
    /** JWT-shaped, as a service token is; the stub verifier decides what it is. */
    private static final String SERVICE_TOKEN = "eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiJhZ2VudHM6YXctYmFuay0xIn0.c2ln";
    private static final McpServer LENDING = McpServer.builder().serverId("crm").workspaceId("retail-lending")
            .allowedUsers(new AllowedCallers(List.of("lending-officers"), null, List.of("loan-onboarding"), null))
            .build();

    private McpCallerAuthenticator authenticator;
    private AuditWriter audit;

    @BeforeEach
    void setUp() {
        ApiKeyRepository keys = mock(ApiKeyRepository.class);
        when(keys.findByKeyHash(any())).thenReturn(Optional.empty());
        when(keys.findByKeyHash(ApiKeyGenerator.hash(KEY))).thenReturn(Optional.of(ApiKey.builder().id("k-bundle")
                .workspaceId("retail-lending").name("agent-aw-bank-1").keyHash(ApiKeyGenerator.hash(KEY))
                .status(ApiKeyStatus.ACTIVE).build()));
        authenticator = new McpCallerAuthenticator(keys);
        authenticator.setUserTokens(token -> switch (token) {
            case "priya-token" -> new UserTokenVerifier.Verified(new UserTokenVerifier.VerifiedUser(
                    "http://localhost:8090", "u-priya", "priya@bank.example", List.of("lending-officers"),
                    "retail-lending", List.of("retail-lending"), List.of()));
            case "meena-token" -> new UserTokenVerifier.Verified(new UserTokenVerifier.VerifiedUser(
                    "http://localhost:8090", "u-meena", "meena@bank.example", List.of("contact-centre"),
                    "retail-lending", List.of("retail-lending"), List.of()));
            case "narrow-priya" -> new UserTokenVerifier.Verified(new UserTokenVerifier.VerifiedUser(
                    "http://localhost:8090", "u-priya", "priya@bank.example", List.of("lending-officers"),
                    "retail-lending", List.of("retail-lending"), List.of("mcp:read", "mcp:call:crm/get_lead")));
            default -> new UserTokenVerifier.NoUser("unknown");
        });
        authenticator.setServiceTokens(token -> SERVICE_TOKEN.equals(token)
                ? new ServiceTokenVerifier.Service(new ServiceTokenVerifier.ServiceCaller("http://localhost:8090",
                        "agents:aw-bank-1", null, "retail-lending", List.of("mcp:read", "mcp:call:crm/get_lead"),
                        "loan-onboarding"))
                : new ServiceTokenVerifier.NotService());
        audit = mock(AuditWriter.class);
    }

    @Test
    void listingAndCallingDecideTheSameCaller_forPriyaMeenaAndNoUser() {
        for (var c : List.of(new Object[]{"priya-token", true}, new Object[]{"meena-token", false},
                new Object[]{null, false})) {
            String delegated = (String) c[0];
            boolean expected = (boolean) c[1];
            assertThat(listed(KEY, delegated)).as("tools/list with %s", delegated).isEqualTo(expected);
            assertThat(called(KEY, delegated, "get_lead")).as("tools/call with %s", delegated).isEqualTo(expected);
        }
    }

    @Test
    void theToolIntentAuditNamesTheDelegatedUserBesideTheKey() {
        McpRequest request = request(KEY, "priya-token", "get_lead");
        new McpAuthFilter(authenticator).filter(request, r -> new McpAuditPreFilter(audit).filter(r,
                x -> McpResponse.builder().httpStatus(200).build()));
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(events.capture());
        AuditEvent intent = events.getAllValues().stream().filter(e -> "MCP_TOOL_INTENT".equals(e.eventType()))
                .findFirst().orElseThrow();
        assertThat(intent.payload()).containsEntry("user_id", "u-priya").containsEntry("user_email", "priya@bank.example")
                .containsEntry("user_groups", List.of("lending-officers")).containsEntry("auth_method", "api_key")
                .containsEntry("api_key_id", "k-bundle").containsEntry("caller", "agent-aw-bank-1")
                .containsEntry("delegated_user", true);
    }

    @Test
    void cAuth_aServiceTokenIsTheCaller_itsAgentCountsForAllowedUsers_andNarrowScopesNameTheTools() {
        // The runtime's own call, no user: its agent is on the server's agents list.
        assertThat(listed(SERVICE_TOKEN, null)).isTrue();
        assertThat(called(SERVICE_TOKEN, null, "get_lead")).isTrue();
        // A tool its narrow scopes do not name: not listed, and refused on call.
        assertThat(listable(SERVICE_TOKEN, null, "create_customer")).isFalse();
        McpResponse refused = new McpAuthFilter(authenticator).filter(request(SERVICE_TOKEN, null, "create_customer"),
                r -> McpResponse.builder().httpStatus(200).build());
        assertThat(refused.getHttpStatus()).isEqualTo(403);
        assertThat(refused.getErrorCode()).isEqualTo("MCP_SCOPE_DENIED");
        // The delegated user's token narrows too, on an API key call.
        assertThat(listable(KEY, "narrow-priya", "create_customer")).isFalse();
        assertThat(listable(KEY, "narrow-priya", "get_lead")).isTrue();
        assertThat(new McpAuthFilter(authenticator).filter(request(KEY, "narrow-priya", "create_customer"),
                r -> McpResponse.builder().httpStatus(200).build()).getErrorCode()).isEqualTo("MCP_SCOPE_DENIED");
    }

    @Test
    void theToolIntentAuditRecordsEveryTokenNarrowScope() {
        McpRequest service = request(SERVICE_TOKEN, null, "get_lead");
        new McpAuthFilter(authenticator).filter(service, r -> new McpAuditPreFilter(audit).filter(r,
                x -> McpResponse.builder().httpStatus(200).build()));
        McpRequest delegated = request(KEY, "narrow-priya", "get_lead");
        new McpAuthFilter(authenticator).filter(delegated, r -> new McpAuditPreFilter(audit).filter(r,
                x -> McpResponse.builder().httpStatus(200).build()));

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(events.capture());
        List<AuditEvent> intents = events.getAllValues().stream()
                .filter(e -> "MCP_TOOL_INTENT".equals(e.eventType())).toList();
        assertThat(intents).anySatisfy(intent -> assertThat(intent.payload()).containsEntry("scopes",
                List.of("mcp:read", "mcp:call:crm/get_lead")));
        assertThat(intents).anySatisfy(intent -> assertThat(intent.payload()).containsEntry("delegated_user_scopes",
                List.of("mcp:read", "mcp:call:crm/get_lead")));
    }

    // ---------------------------------------------------------------- the two paths

    /** tools/list: as NativeMcpEndpointFilter and DvaraNativeMcpHandler.listable decide a server. */
    private boolean listed(String bearer, String delegated) {
        McpCaller caller = ((McpAuthOutcome.Authenticated) authenticator.authenticate(bearer)).caller();
        caller = authenticator.withDelegatedUser(caller, delegated);
        return McpCallerAccess.admits(LENDING, McpCallerAccess.of(caller));
    }

    private boolean listable(String bearer, String delegated, String tool) {
        McpCaller caller = authenticator.withDelegatedUser(
                ((McpAuthOutcome.Authenticated) authenticator.authenticate(bearer)).caller(), delegated);
        return McpCallerAccess.admits(LENDING, McpCallerAccess.of(caller)) && caller.mayCallTool("crm", tool);
    }

    /** tools/call: the chain's auth filter, then the registry filter's allowed-users decision. */
    private boolean called(String bearer, String delegated, String tool) {
        List<Boolean> admitted = new ArrayList<>();
        McpResponse response = new McpAuthFilter(authenticator).filter(request(bearer, delegated, tool), r -> {
            admitted.add(McpCallerAccess.admits(LENDING, McpCallerAccess.of(r, null)));
            return McpResponse.builder().httpStatus(200).build();
        });
        return response.getHttpStatus() == 200 && admitted.equals(List.of(true));
    }

    private static McpRequest request(String bearer, String delegated, String tool) {
        return McpRequest.builder().apiKey(bearer).delegatedToken(delegated).serverId("crm").operation("tools/call")
                .toolName(tool).traceId("t-1").body(Map.of()).build();
    }
}
