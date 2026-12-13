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

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Authorization-server metadata the gateway refuses to trust, per MCP 2026-07-28 discovery. */
class AuthorizationServerMetadataResolverTest {

    @Test
    void candidateOrder_forAnIssuerWithAPath_followsTheSpecification() {
        assertThat(AuthorizationServerMetadataResolver.candidateUris("https://auth.example.com/tenant1"))
                .containsExactly(
                        URI.create("https://auth.example.com/.well-known/oauth-authorization-server/tenant1"),
                        URI.create("https://auth.example.com/.well-known/openid-configuration/tenant1"),
                        URI.create("https://auth.example.com/tenant1/.well-known/openid-configuration"));
    }

    @Test
    void candidateOrder_forAnIssuerWithoutAPath() {
        assertThat(AuthorizationServerMetadataResolver.candidateUris("https://auth.example.com"))
                .containsExactly(
                        URI.create("https://auth.example.com/.well-known/oauth-authorization-server"),
                        URI.create("https://auth.example.com/.well-known/openid-configuration"));
    }

    @Test
    void fallsThroughMissingDocuments_toOpenIdDiscovery() {
        List<URI> asked = new ArrayList<>();
        var resolver = new AuthorizationServerMetadataResolver(uri -> {
            asked.add(uri);
            return uri.getPath().contains("openid-configuration")
                    ? Optional.of(OAuthTestTokens.asMetadata("https://auth.example.com")) : Optional.empty();
        }, true);

        var metadata = resolver.resolve("https://auth.example.com");

        assertThat(metadata.jwksUri()).isEqualTo(URI.create("https://auth.example.com/jwks"));
        assertThat(asked).hasSize(2);
    }

    @Test
    void metadataNamingAnotherIssuer_isRefused_evenIfALaterUrlWouldMatch() {
        // The specification's example: a document at the attacker's URL claiming the honest issuer.
        var resolver = new AuthorizationServerMetadataResolver(
                uri -> Optional.of(OAuthTestTokens.asMetadata("https://honest.example")), true);

        assertThatThrownBy(() -> resolver.resolve("https://attacker.example"))
                .isInstanceOf(AuthorizationServerMetadataResolver.DiscoveryException.class)
                .hasMessageContaining("names issuer https://honest.example");
    }

    @Test
    void issuerInMetadata_mustBeIdentical_notMerelyEquivalent() {
        var resolver = new AuthorizationServerMetadataResolver(
                uri -> Optional.of(OAuthTestTokens.asMetadata("https://auth.example.com/")), true);

        assertThatThrownBy(() -> resolver.resolve("https://auth.example.com"))
                .hasMessageContaining("refusing to use it");
    }

    @Test
    void missingPkceSupport_isRefused() {
        Map<String, Object> noPkce = new HashMap<>(OAuthTestTokens.asMetadata("https://auth.example.com"));
        noPkce.remove("code_challenge_methods_supported");
        var resolver = new AuthorizationServerMetadataResolver(uri -> Optional.of(noPkce), true);

        assertThatThrownBy(() -> resolver.resolve("https://auth.example.com")).hasMessageContaining("PKCE");
    }

    @Test
    void plainOnlyPkce_isRefused() {
        Map<String, Object> plainOnly = new HashMap<>(OAuthTestTokens.asMetadata("https://auth.example.com"));
        plainOnly.put("code_challenge_methods_supported", List.of("plain"));
        var resolver = new AuthorizationServerMetadataResolver(uri -> Optional.of(plainOnly), true);

        assertThatThrownBy(() -> resolver.resolve("https://auth.example.com")).hasMessageContaining("S256");
    }

    @Test
    void pkceCheck_canBeTurnedOff() {
        Map<String, Object> noPkce = new HashMap<>(OAuthTestTokens.asMetadata("https://auth.example.com"));
        noPkce.remove("code_challenge_methods_supported");
        var resolver = new AuthorizationServerMetadataResolver(uri -> Optional.of(noPkce), false);

        assertThat(resolver.resolve("https://auth.example.com").issuer()).isEqualTo("https://auth.example.com");
    }

    @Test
    void aPlainHttpJwksUri_isRefused() {
        Map<String, Object> http = new HashMap<>(OAuthTestTokens.asMetadata("https://auth.example.com"));
        http.put("jwks_uri", "http://auth.example.com/jwks");
        var resolver = new AuthorizationServerMetadataResolver(uri -> Optional.of(http), true);

        assertThatThrownBy(() -> resolver.resolve("https://auth.example.com")).hasMessageContaining("not https");
    }

    @Test
    void noMetadataAnywhere_isADiscoveryFailure() {
        var resolver = new AuthorizationServerMetadataResolver(uri -> Optional.empty(), true);

        assertThatThrownBy(() -> resolver.resolve("https://auth.example.com"))
                .hasMessageContaining("No authorization server metadata");
    }
}
