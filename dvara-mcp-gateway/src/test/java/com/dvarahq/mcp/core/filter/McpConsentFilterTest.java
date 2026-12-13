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
package com.dvarahq.mcp.core.filter;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.signin.McpConsentGrant;
import com.dvarahq.gateway.core.mcp.signin.McpConsentGrantRepository;
import com.dvarahq.gateway.core.mcp.signin.McpIdentityProvider;
import com.dvarahq.gateway.core.mcp.signin.McpIdpPreset;
import com.dvarahq.gateway.core.mcp.signin.McpSignInSettings;
import com.dvarahq.gateway.core.mcp.signin.McpSignInSettingsRepository;
import com.dvarahq.mcp.core.auth.McpManagedIdentityProviders;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A token from a provider that asks for consent may use a server or tool only when the user's grant for that
 * client covers it; otherwise the call is refused with the consent page's address, and the refusal is recorded.
 * Every other caller passes untouched.
 */
class McpConsentFilterTest {

    static final String ISSUER = "https://dvara.okta.com/oauth2/default";

    private final List<McpConsentGrant> grants = new ArrayList<>();
    private final List<AuditEvent> audit = new ArrayList<>();
    private final AtomicInteger passed = new AtomicInteger();
    private McpSignInSettings settings;

    private final McpFilterChain chain = req -> {
        passed.incrementAndGet();
        return McpResponse.builder().httpStatus(200).body(Map.of("ok", true)).build();
    };

    @BeforeEach
    void setUp() {
        settings = new McpSignInSettings(List.of(provider(true)), "https://fd.example.com");
    }

    static McpIdentityProvider provider(boolean consent) {
        return McpIdpPreset.OKTA.fill(Map.of("domain", "dvara.okta.com")).provider().toBuilder()
                .id("okta").name("Okta").consentRequired(consent).consentClientId("0oa-consent").build();
    }

    private McpConsentFilter filter() {
        McpManagedIdentityProviders providers = new McpManagedIdentityProviders(new McpSignInSettingsRepository() {
            @Override
            public Current current() {
                return new Current(settings, 1, null, null);
            }

            @Override
            public long save(McpSignInSettings s, String actor, long expected) {
                throw new UnsupportedOperationException();
            }
        });
        McpConsentGrantRepository repo = new McpConsentGrantRepository() {
            @Override
            public Optional<McpConsentGrant> find(String w, String i, String u, String c) {
                return grants.stream().filter(g -> g.workspaceId().equals(w) && g.issuer().equals(i)
                        && g.userKey().equals(u) && g.clientId().equals(c)).findFirst();
            }

            @Override
            public Optional<McpConsentGrant> findById(String id) {
                return Optional.empty();
            }

            @Override
            public List<McpConsentGrant> findAll() {
                return grants;
            }

            @Override
            public McpConsentGrant save(McpConsentGrant grant) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean delete(String id) {
                throw new UnsupportedOperationException();
            }
        };
        AuditWriter writer = audit::add;
        return new McpConsentFilter(providers, repo, writer);
    }

    private static McpRequest call(String tool) {
        McpRequest r = McpRequest.builder().serverId("notes").workspaceId("ws-1").operation("tools/call")
                .toolName(tool).traceId("t-1").build();
        r.setAuthMethod("oauth");
        r.setAuthIssuer(ISSUER);
        r.setClientId("0oa-desktop");
        r.setCallerClaims(Map.of("uid", "00u-alice", "sub", "alice@example.com"));
        return r;
    }

    private void grant(McpConsentGrant.ServerGrant... servers) {
        grants.add(new McpConsentGrant("g1", "ws-1", ISSUER, "00u-alice", "0oa-desktop", List.of(servers), "alice",
                Instant.now(), Instant.now()));
    }

    @Test
    void withNoGrant_theCallIsRefused_withTheConsentLink_andRecorded() {
        McpResponse response = filter().filter(call("search"), chain);

        assertThat(passed).hasValue(0);
        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo(McpConsentFilter.CONSENT_REQUIRED);
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) response.getBody().get("error");
        assertThat(error.get(McpConsentFilter.CONSENT_URL)).isEqualTo("https://fd.example.com/mcp-consent?provider=okta"
                + "&client_id=0oa-desktop&workspace=ws-1&server=notes&tool=search");
        assertThat(error.get(McpConsentFilter.ELICITATION_ID)).isNotNull();
        assertThat(audit).hasSize(1);
        assertThat(audit.get(0).eventType()).isEqualTo("MCP_AUTH_REFUSED");
        assertThat(audit.get(0).payload()).containsEntry("reason", "MCP_CONSENT_REQUIRED")
                .containsEntry("user_id", "00u-alice").containsEntry("client_id", "0oa-desktop")
                .containsEntry("server_id", "notes").containsEntry("tool", "search");
        assertThat(audit.get(0).workspaceId()).isEqualTo("ws-1");
    }

    @Test
    void aGrantForTheTool_letsItThrough_andNoOtherTool() {
        grant(new McpConsentGrant.ServerGrant("notes", false, List.of("search")));

        assertThat(filter().filter(call("search"), chain).getHttpStatus()).isEqualTo(200);
        assertThat(filter().filter(call("delete"), chain).getErrorCode()).isEqualTo(McpConsentFilter.CONSENT_REQUIRED);
        assertThat(passed).hasValue(1);
    }

    @Test
    void aGrantForAllTools_coversEveryToolOnThatServer_only() {
        grant(new McpConsentGrant.ServerGrant("notes", true, List.of()));

        assertThat(filter().filter(call("delete"), chain).getHttpStatus()).isEqualTo(200);
        McpRequest other = call("read");
        other.setServerId("files");
        assertThat(filter().filter(other, chain).getErrorCode()).isEqualTo(McpConsentFilter.CONSENT_REQUIRED);
    }

    @Test
    void aGrantForAnotherClient_orUser_orWorkspace_doesNotCount() {
        grant(new McpConsentGrant.ServerGrant("notes", true, List.of()));

        McpRequest otherClient = call("search");
        otherClient.setClientId("0oa-other");
        McpRequest otherUser = call("search");
        otherUser.setCallerClaims(Map.of("uid", "00u-bob"));
        McpRequest otherWorkspace = call("search");
        otherWorkspace.setWorkspaceId("ws-2");
        for (McpRequest r : List.of(otherClient, otherUser, otherWorkspace)) {
            assertThat(filter().filter(r, chain).getErrorCode()).isEqualTo(McpConsentFilter.CONSENT_REQUIRED);
        }
        assertThat(passed).hasValue(0);
    }

    @Test
    void theUserIsNamedByTheProvidersUserClaim_notSub() {
        // Okta's preset names the user by uid; a grant keyed by the sub would never match.
        grants.add(new McpConsentGrant("g1", "ws-1", ISSUER, "alice@example.com", "0oa-desktop",
                List.of(new McpConsentGrant.ServerGrant("notes", true, List.of())), null, Instant.now(), Instant.now()));

        assertThat(filter().filter(call("search"), chain).getErrorCode()).isEqualTo(McpConsentFilter.CONSENT_REQUIRED);
    }

    @Test
    void anotherUseOfTheServer_needsTheServerInTheGrant() {
        McpRequest read = McpRequest.builder().serverId("notes").workspaceId("ws-1").operation("resources/read").build();
        read.setAuthMethod("oauth");
        read.setAuthIssuer(ISSUER);
        read.setClientId("0oa-desktop");
        read.setCallerClaims(Map.of("uid", "00u-alice"));

        McpResponse refused = filter().filter(read, chain);
        assertThat(refused.getErrorCode()).isEqualTo(McpConsentFilter.CONSENT_REQUIRED);
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) refused.getBody().get("error");
        assertThat((String) error.get(McpConsentFilter.CONSENT_URL)).endsWith("&server=notes");

        grant(new McpConsentGrant.ServerGrant("notes", false, List.of("search")));
        assertThat(filter().filter(read, chain).getHttpStatus()).isEqualTo(200);
    }

    @Test
    void apiKeys_otherIssuers_andProvidersWithoutConsent_passUntouched() {
        McpRequest key = McpRequest.builder().serverId("notes").workspaceId("ws-1").operation("tools/call")
                .toolName("search").build();
        key.setAuthMethod("api_key");
        assertThat(filter().filter(key, chain).getHttpStatus()).isEqualTo(200);

        McpRequest envIssuer = call("search");
        envIssuer.setAuthIssuer("https://other.example.com");
        assertThat(filter().filter(envIssuer, chain).getHttpStatus()).isEqualTo(200);

        settings = new McpSignInSettings(List.of(provider(false)), "https://fd.example.com");
        assertThat(filter().filter(call("search"), chain).getHttpStatus()).isEqualTo(200);
        assertThat(passed).hasValue(3);
        assertThat(audit).isEmpty();
    }

    @Test
    void aTokenWithoutTheUserClaim_orAClient_orNoConsentPage_isRefusedAsUnavailable() {
        McpRequest noUser = call("search");
        noUser.setCallerClaims(Map.of("sub", "alice"));
        McpResponse r1 = filter().filter(noUser, chain);
        assertThat(r1.getErrorCode()).isEqualTo(McpConsentFilter.CONSENT_UNAVAILABLE);
        assertThat(r1.getErrorMessage()).contains("uid");

        McpRequest noClient = call("search");
        noClient.setClientId(null);
        assertThat(filter().filter(noClient, chain).getErrorCode()).isEqualTo(McpConsentFilter.CONSENT_UNAVAILABLE);

        settings = new McpSignInSettings(List.of(provider(true)), null);
        McpResponse r3 = filter().filter(call("search"), chain);
        assertThat(r3.getErrorCode()).isEqualTo(McpConsentFilter.CONSENT_UNAVAILABLE);
        assertThat(r3.getErrorMessage()).contains("no consent page");
        assertThat(passed).hasValue(0);
    }

    @Test
    void runsAfterTheRegistry_soTheServerExistsAndTheToolIsItsOwn() {
        McpRegistryFilter registry = new McpRegistryFilter(null, null, io.micrometer.observation.ObservationRegistry.NOOP);
        assertThat(filter().order()).isGreaterThan(registry.order());
    }
}
