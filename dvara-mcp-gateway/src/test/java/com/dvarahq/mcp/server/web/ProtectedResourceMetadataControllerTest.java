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
package com.dvarahq.mcp.server.web;

import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.mcp.core.auth.McpAccessTokenValidator;
import com.dvarahq.mcp.core.auth.McpCallerAuthenticator;
import com.dvarahq.mcp.core.auth.McpOAuthProperties;
import com.dvarahq.mcp.core.auth.OAuthTestTokens;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** RFC 9728 protected-resource metadata. */
class ProtectedResourceMetadataControllerTest {

    private final OAuthTestTokens tokens = new OAuthTestTokens();

    private ProtectedResourceMetadataController controller(boolean enabled) {
        McpOAuthProperties properties = tokens.properties();
        properties.setEnabled(enabled);
        return new ProtectedResourceMetadataController(new McpCallerAuthenticator(mock(ApiKeyRepository.class),
                properties, new McpAccessTokenValidator(properties, tokens.keys())));
    }

    private static MockHttpServletRequest get(String path) {
        return new MockHttpServletRequest("GET", path);
    }

    @Test
    void thePathInsertedDocument_namesTheResourceAndEveryAuthorizationServer() {
        var response = controller(true).metadata(get("/.well-known/oauth-protected-resource/mcp"));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody())
                .containsEntry("resource", OAuthTestTokens.RESOURCE)
                .containsEntry("authorization_servers", List.of(OAuthTestTokens.ISSUER_A, OAuthTestTokens.ISSUER_B))
                .containsEntry("scopes_supported", List.of("mcp:read", "mcp:call"))
                .containsEntry("bearer_methods_supported", List.of("header"));
    }

    @Test
    void theRootDocument_isServedToo() {
        assertThat(controller(true).metadata(get("/.well-known/oauth-protected-resource")).getStatusCode().value())
                .isEqualTo(200);
    }

    @Test
    void anotherPath_is404() {
        assertThat(controller(true).metadata(get("/.well-known/oauth-protected-resource/other")).getStatusCode().value())
                .isEqualTo(404);
    }

    /** An identity provider set in the control plane is advertised after the environment's issuers. */
    @Test
    void anIssuerFromControlPlane_isAdvertisedToo() {
        McpOAuthProperties properties = tokens.properties();
        McpAccessTokenValidator validator = new McpAccessTokenValidator(properties, tokens.keys());
        McpOAuthProperties.AuthorizationServer managed = new McpOAuthProperties.AuthorizationServer();
        managed.setIssuer("https://dvara.okta.com/oauth2/default");
        validator.setAdditionalServers(() -> List.of(managed));
        var controller = new ProtectedResourceMetadataController(new McpCallerAuthenticator(
                mock(ApiKeyRepository.class), properties, validator));

        assertThat(controller.metadata(get("/.well-known/oauth-protected-resource/mcp")).getBody())
                .containsEntry("authorization_servers", List.of(OAuthTestTokens.ISSUER_A, OAuthTestTokens.ISSUER_B,
                        "https://dvara.okta.com/oauth2/default"));
    }

    /** With token sign-in on and no issuer yet anywhere, there is nothing to sign in with, so no document. */
    @Test
    void withNoIssuerYet_thereIsNoDocument() {
        McpOAuthProperties properties = tokens.properties();
        properties.setAuthorizationServers(List.of());
        var controller = new ProtectedResourceMetadataController(new McpCallerAuthenticator(
                mock(ApiKeyRepository.class), properties, new McpAccessTokenValidator(properties, tokens.keys())));

        assertThat(controller.metadata(get("/.well-known/oauth-protected-resource/mcp")).getStatusCode().value())
                .isEqualTo(404);
    }

    @Test
    void withOAuthOff_thereIsNoDocument() {
        assertThat(controller(false).metadata(get("/.well-known/oauth-protected-resource/mcp")).getStatusCode().value())
                .isEqualTo(404);
    }
}
