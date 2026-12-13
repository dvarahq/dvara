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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** One authenticator for API keys and OAuth tokens, and the challenges it writes. */
class McpCallerAuthenticatorTest {

    private final OAuthTestTokens tokens = new OAuthTestTokens();
    private ApiKeyRepository apiKeys;
    private McpOAuthProperties properties;
    private McpCallerAuthenticator authenticator;
    private String rawKey;

    @BeforeEach
    void setUp() {
        apiKeys = mock(ApiKeyRepository.class);
        rawKey = ApiKeyGenerator.generatePlaintext();
        when(apiKeys.findByKeyHash(ApiKeyGenerator.hash(rawKey))).thenReturn(Optional.of(ApiKey.builder()
                .id("key-1").workspaceId("ws-1").name("ci-key").status(ApiKeyStatus.ACTIVE)
                .createdAt(Instant.now()).build()));
        properties = tokens.properties();
        authenticator = new McpCallerAuthenticator(apiKeys, properties,
                new McpAccessTokenValidator(properties, tokens.keys()));
    }

    @Test
    void aValidToken_authenticatesAsItsSubjectInItsWorkspace() {
        var outcome = authenticator.authenticate(tokens.token(c -> { }));

        assertThat(outcome).isInstanceOf(McpAuthOutcome.Authenticated.class);
        McpCaller caller = ((McpAuthOutcome.Authenticated) outcome).caller();
        assertThat(caller.method()).isEqualTo(McpCaller.Method.OAUTH);
        assertThat(caller.workspaceId()).isEqualTo("ws-1");
        assertThat(caller.principal()).isEqualTo("alice");
        assertThat(caller.issuer()).isEqualTo(OAuthTestTokens.ISSUER_A);
        assertThat(caller.apiKeyId()).isNull();
        verify(apiKeys, never()).findByKeyHash(any());
    }

    @Test
    void anApiKeyStillWorks_withOAuthOn() {
        var outcome = authenticator.authenticate(rawKey);

        McpCaller caller = ((McpAuthOutcome.Authenticated) outcome).caller();
        assertThat(caller.method()).isEqualTo(McpCaller.Method.API_KEY);
        assertThat(caller.apiKeyId()).isEqualTo("key-1");
    }

    /**
     * /v1 refuses a key past its expiry with 401 api_key_expired; this plane served it. Refused here with
     * 401 MCP_AUTH_EXPIRED, an invalid_token challenge with OAuth on, and recorded as API_KEY_EXPIRED_BLOCK.
     */
    @Test
    void anExpiredApiKey_is401Expired_andIsRecorded() {
        String expired = ApiKeyGenerator.generatePlaintext();
        when(apiKeys.findByKeyHash(ApiKeyGenerator.hash(expired))).thenReturn(Optional.of(ApiKey.builder()
                .id("key-2").workspaceId("ws-1").name("old-key").keyPrefix("dvara_old").status(ApiKeyStatus.ACTIVE)
                .expiresAt(Instant.now().minusSeconds(60)).build()));
        var audit = mock(com.dvarahq.core.audit.AuditWriter.class);
        authenticator.setAuditWriter(audit);

        var outcome = authenticator.authenticate(expired);

        assertThat(outcome).isInstanceOf(McpAuthOutcome.Refused.class);
        var refused = (McpAuthOutcome.Refused) outcome;
        assertThat(refused.status()).isEqualTo(401);
        assertThat(refused.code()).isEqualTo("MCP_AUTH_EXPIRED");
        assertThat(authenticator.challenge(refused)).get().asString().contains("error=\"invalid_token\"");
        var event = org.mockito.ArgumentCaptor.forClass(com.dvarahq.core.audit.AuditEvent.class);
        verify(audit).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo("API_KEY_EXPIRED_BLOCK");
        assertThat(event.getValue().workspaceId()).isEqualTo("ws-1");
        assertThat(event.getValue().payload()).containsEntry("plane", "mcp")
                .containsEntry("error_code", "MCP_AUTH_EXPIRED").containsEntry("key_id", "key-2")
                .doesNotContainValue(expired);
    }

    /** Revoked wins over expired, as on /v1, so a key that is both is recorded once, as revoked. */
    @Test
    void aRevokedAndExpiredApiKey_isRevoked() {
        String both = ApiKeyGenerator.generatePlaintext();
        when(apiKeys.findByKeyHash(ApiKeyGenerator.hash(both))).thenReturn(Optional.of(ApiKey.builder()
                .id("key-3").workspaceId("ws-1").status(ApiKeyStatus.REVOKED)
                .expiresAt(Instant.now().minusSeconds(60)).build()));

        assertThat(((McpAuthOutcome.Refused) authenticator.authenticate(both)).code()).isEqualTo("MCP_AUTH_REVOKED");
    }

    @Test
    void apiKeys_canBeTurnedOff() {
        properties.setApiKeysEnabled(false);

        var outcome = (McpAuthOutcome.Refused) authenticator.authenticate(rawKey);

        assertThat(outcome.status()).isEqualTo(401);
        assertThat(outcome.code()).isEqualTo("MCP_TOKEN_INVALID");
        verify(apiKeys, never()).findByKeyHash(any());
    }

    @Test
    void aTokenForAnotherResource_is401InvalidToken_withAChallenge() {
        var refused = (McpAuthOutcome.Refused) authenticator.authenticate(
                tokens.token(c -> c.audience("https://other.example.com")));

        assertThat(refused.status()).isEqualTo(401);
        assertThat(refused.bearerError()).isEqualTo("invalid_token");
        assertThat(authenticator.challenge(refused)).hasValueSatisfying(value -> assertThat(value)
                .startsWith("Bearer resource_metadata=\"https://gateway.example.com/.well-known/oauth-protected-resource/mcp\"")
                .contains("error=\"invalid_token\"")
                .contains("error_description=\"Token was not issued for this resource"));
    }

    @Test
    void aMissingCredential_isChallengedWithTheMetadataAndTheScopes() {
        var refused = (McpAuthOutcome.Refused) authenticator.authenticate(null);

        assertThat(authenticator.challenge(refused)).hasValue(
                "Bearer resource_metadata=\"https://gateway.example.com/.well-known/oauth-protected-resource/mcp\", "
                        + "scope=\"mcp:read mcp:call\"");
    }

    @Test
    void aTokenWithoutTheScope_is403InsufficientScope_namingTheScope() {
        var caller = ((McpAuthOutcome.Authenticated) authenticator.authenticate(
                tokens.token(c -> c.claim("scope", "mcp:read")))).caller();

        assertThat(authenticator.authorize(caller, "tools/list")).isEmpty();
        var refused = authenticator.authorize(caller, "tools/call").orElseThrow();
        assertThat(refused.status()).isEqualTo(403);
        assertThat(authenticator.challenge(refused)).hasValueSatisfying(value -> assertThat(value)
                .contains("error=\"insufficient_scope\"").contains("scope=\"mcp:call\""));
    }

    @Test
    void aTokensGroupsAndSubReachTheCaller_anApiKeyHasNone() {
        // Okta sends groups as a list. The caller keeps them for policy; the text-only claims map cannot.
        var caller = ((McpAuthOutcome.Authenticated) authenticator.authenticate(tokens.token(c -> c
                .claim("groups", java.util.List.of("lending-officers", "everyone"))))).caller();

        assertThat(caller.groups()).containsExactly("lending-officers", "everyone");
        assertThat(caller.subject()).isNotBlank();
        assertThat(caller.claims()).doesNotContainKey("groups");
        assertThat(((McpAuthOutcome.Authenticated) authenticator.authenticate(rawKey)).caller().groups()).isEmpty();
    }

    @Test
    void aTokenWithNoScopes_isNotUnrestricted_unlikeAnUnscopedKey() {
        var caller = ((McpAuthOutcome.Authenticated) authenticator.authenticate(
                tokens.token(c -> c.claim("scope", null)))).caller();

        assertThat(authenticator.authorize(caller, "tools/call")).isPresent();
        assertThat(authenticator.authorize(((McpAuthOutcome.Authenticated) authenticator.authenticate(rawKey)).caller(),
                "tools/call")).isEmpty();
    }

    @Test
    void withOAuthOff_aJwtIsJustAnUnknownApiKey_andNoChallengeIsSent() {
        when(apiKeys.findByKeyHash(any())).thenReturn(Optional.empty());
        McpCallerAuthenticator keysOnly = new McpCallerAuthenticator(apiKeys);

        var refused = (McpAuthOutcome.Refused) keysOnly.authenticate(tokens.token(c -> { }));

        assertThat(refused.code()).isEqualTo("MCP_AUTH_INVALID");
        assertThat(keysOnly.challenge(refused)).isEmpty();
    }

    @Test
    void theErrorDescription_cannotBreakOutOfItsQuotedString() {
        var refused = new McpAuthOutcome.Refused(401, "X", "bad \"quote\" and \\ slash\n", "invalid_token", null);

        assertThat(authenticator.challenge(refused).orElseThrow()).contains("error_description=\"bad  quote  and   slash \"");
    }

    @Test
    void metadataUrl_insertsTheWellKnownPrefixBeforeTheResourcePath() {
        assertThat(McpCallerAuthenticator.resourceMetadataUrl("https://gw.example.com/mcp"))
                .isEqualTo("https://gw.example.com/.well-known/oauth-protected-resource/mcp");
        assertThat(McpCallerAuthenticator.resourceMetadataUrl("https://gw.example.com:8443"))
                .isEqualTo("https://gw.example.com:8443/.well-known/oauth-protected-resource");
        assertThat(McpCallerAuthenticator.resourceMetadataUrl("https://gw.example.com/"))
                .isEqualTo("https://gw.example.com/.well-known/oauth-protected-resource");
    }

    @Test
    void propertiesValidation_refusesWhatWouldAcceptTheWrongTokens() {
        McpOAuthProperties p = tokens.properties();
        p.setResource(null);
        org.assertj.core.api.Assertions.assertThatThrownBy(p::validate).hasMessageContaining("resource is required");

        p = tokens.properties();
        p.setResource("https://gw.example.com/mcp#frag");
        org.assertj.core.api.Assertions.assertThatThrownBy(p::validate).hasMessageContaining("without a fragment");

        p = tokens.properties();
        p.setResource("http://gw.example.com/mcp");
        org.assertj.core.api.Assertions.assertThatThrownBy(p::validate).hasMessageContaining("https");

        p = tokens.properties();
        p.setAuthorizationServers(List.of());
        org.assertj.core.api.Assertions.assertThatThrownBy(p::validate).hasMessageContaining("at least one");

        p = tokens.properties();
        p.getAuthorizationServers().get(0).setIssuer("http://as.example.com");
        org.assertj.core.api.Assertions.assertThatThrownBy(p::validate).hasMessageContaining("https URL");

        McpOAuthProperties off = new McpOAuthProperties();
        off.validate(); // disabled: nothing is required
    }
}
