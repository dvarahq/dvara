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

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Which OAuth clients may call, now that DCR is deprecated for Client ID Metadata Documents. */
class McpClientPolicyTest {

    private static final String CIMD = "https://app.example.com/oauth/client-metadata.json";
    private static final Clock SEPT_29 = Clock.fixed(Instant.parse("2026-09-29T12:00:00Z"), ZoneOffset.UTC);

    private static McpClientPolicy policy(McpOAuthProperties.Clients clients) {
        return new McpClientPolicy(clients, SEPT_29);
    }

    private static McpOAuthProperties.Clients clients(List<String> allowed) {
        McpOAuthProperties.Clients c = new McpOAuthProperties.Clients();
        c.setAllowed(allowed);
        return c;
    }

    @Test
    void classification_followsTheShapeMcpRequiresOfACimdClientId() {
        assertThat(McpClientIdentity.classify(CIMD)).isEqualTo(McpClientIdentity.Registration.METADATA_DOCUMENT);
        assertThat(McpClientIdentity.classify("https://app.example.com"))
                .as("no path").isEqualTo(McpClientIdentity.Registration.REGISTERED);
        assertThat(McpClientIdentity.classify("https://app.example.com/"))
                .as("root path").isEqualTo(McpClientIdentity.Registration.REGISTERED);
        assertThat(McpClientIdentity.classify("http://app.example.com/client.json"))
                .as("not https").isEqualTo(McpClientIdentity.Registration.REGISTERED);
        assertThat(McpClientIdentity.classify("https://app.example.com/c.json#x"))
                .as("fragment").isEqualTo(McpClientIdentity.Registration.REGISTERED);
        assertThat(McpClientIdentity.classify("0oa1b2c3d4")).isEqualTo(McpClientIdentity.Registration.REGISTERED);
        assertThat(McpClientIdentity.classify(null)).isEqualTo(McpClientIdentity.Registration.NONE);
    }

    @Test
    void aMetadataDocumentClient_isAccepted_andNotDeprecated() {
        var decision = policy(clients(List.of())).evaluate(CIMD);

        assertThat(decision).isInstanceOf(McpClientPolicy.Accepted.class);
        assertThat(((McpClientPolicy.Accepted) decision).client().deprecated()).isFalse();
    }

    @Test
    void aPresumedDynamicClient_isAcceptedThroughTheDeprecationWindow_markedDeprecated() {
        var decision = policy(clients(List.of())).evaluate("dyn-3f9a");

        McpClientIdentity client = ((McpClientPolicy.Accepted) decision).client();
        assertThat(client.deprecated()).isTrue();
        assertThat(client.registration()).isEqualTo(McpClientIdentity.Registration.REGISTERED);
    }

    @Test
    void afterTheSunset_aPresumedDynamicClient_isRefused() {
        McpOAuthProperties.Clients c = clients(List.of());
        c.setDcrSunset(LocalDate.parse("2026-09-28"));

        var decision = policy(c).evaluate("dyn-3f9a");

        assertThat(decision).isInstanceOf(McpClientPolicy.Refused.class);
        assertThat(((McpClientPolicy.Refused) decision).code()).isEqualTo("MCP_CLIENT_REGISTRATION_DEPRECATED");
    }

    @Test
    void onTheSunsetDayItself_itIsStillAccepted() {
        McpOAuthProperties.Clients c = clients(List.of());
        c.setDcrSunset(LocalDate.parse("2026-09-29"));

        assertThat(policy(c).evaluate("dyn-3f9a")).isInstanceOf(McpClientPolicy.Accepted.class);
    }

    @Test
    void requiringMetadataDocuments_refusesEveryOtherClient_butNotAMetadataDocument() {
        McpOAuthProperties.Clients c = clients(List.of());
        c.setRequireMetadataDocument(true);

        assertThat(policy(c).evaluate("dyn-3f9a")).isInstanceOf(McpClientPolicy.Refused.class);
        assertThat(policy(c).evaluate(null)).isInstanceOf(McpClientPolicy.Refused.class);
        assertThat(policy(c).evaluate(CIMD)).isInstanceOf(McpClientPolicy.Accepted.class);
    }

    @Test
    void anAllowList_isTheWholeAnswer() {
        McpClientPolicy policy = policy(clients(List.of("corp-app-01", "https://clients.example.com/mcp/")));

        var preRegistered = (McpClientPolicy.Accepted) policy.evaluate("corp-app-01");
        assertThat(preRegistered.client().allowListed()).isTrue();
        assertThat(preRegistered.client().deprecated()).as("listed means pre-registered, not DCR").isFalse();

        assertThat(policy.evaluate("https://clients.example.com/mcp/desktop.json")).isInstanceOf(McpClientPolicy.Accepted.class);
        assertThat(policy.evaluate(CIMD)).as("a metadata document that is not listed")
                .isInstanceOf(McpClientPolicy.Refused.class);
        assertThat(policy.evaluate("some-other-app")).isInstanceOf(McpClientPolicy.Refused.class);
        assertThat(policy.evaluate(null)).isInstanceOf(McpClientPolicy.Refused.class);
    }

    @Test
    void aPrefixEntry_cannotBeEscaped() {
        McpClientPolicy policy = policy(clients(List.of("https://clients.example.com/mcp/")));

        for (String attempt : List.of(
                "https://clients.example.com.evil.example/mcp/x.json",
                "https://evil.example/mcp/x.json",
                "https://clients.example.com/mcp-other/x.json",
                "https://clients.example.com/mcp/../admin/x.json",
                "https://clients.example.com/mcp/%2e%2e/admin/x.json",
                "http://clients.example.com/mcp/x.json")) {
            assertThat(policy.evaluate(attempt)).as(attempt).isInstanceOf(McpClientPolicy.Refused.class);
        }
    }

    @Test
    void aPrefixEntryThatIsNotAnHttpsUrl_isAConfigurationError() {
        McpOAuthProperties p = new OAuthTestTokens().properties();
        p.getClients().setAllowed(List.of("not-a-url/"));

        org.assertj.core.api.Assertions.assertThatThrownBy(p::validate).hasMessageContaining("ends in /");
    }
}
