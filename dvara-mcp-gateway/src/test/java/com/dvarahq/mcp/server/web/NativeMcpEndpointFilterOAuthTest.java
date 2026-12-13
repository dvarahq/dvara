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

import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.apikey.ApiKeyGenerator;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.apikey.ApiKeyStatus;
import com.dvarahq.mcp.core.auth.McpAccessTokenValidator;
import com.dvarahq.mcp.core.auth.McpCallerAuthenticator;
import com.dvarahq.mcp.core.auth.McpOAuthProperties;
import com.dvarahq.mcp.core.auth.OAuthTestTokens;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The native {@code /mcp} guard with OAuth on. */
class NativeMcpEndpointFilterOAuthTest {

    private final OAuthTestTokens tokens = new OAuthTestTokens();
    private NativeMcpEndpointFilter filter;
    private FilterChain chain;
    private String rawKey;

    @BeforeEach
    void setUp() {
        ApiKeyRepository apiKeys = mock(ApiKeyRepository.class);
        rawKey = ApiKeyGenerator.generatePlaintext();
        when(apiKeys.findByKeyHash(any())).thenReturn(Optional.empty());
        when(apiKeys.findByKeyHash(ApiKeyGenerator.hash(rawKey))).thenReturn(Optional.of(ApiKey.builder()
                .id("k1").workspaceId("ws-key").name("key").status(ApiKeyStatus.ACTIVE).build()));
        McpOAuthProperties properties = tokens.properties();
        filter = new NativeMcpEndpointFilter(new McpCallerAuthenticator(apiKeys, properties,
                new McpAccessTokenValidator(properties, tokens.keys())), List.of(), null);
        chain = mock(FilterChain.class);
    }

    private MockHttpServletRequest post(String bearer) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/mcp");
        req.setServletPath("/mcp");
        req.addHeader("Accept", "application/json, text/event-stream");
        if (bearer != null) {
            req.addHeader("Authorization", "Bearer " + bearer);
        }
        return req;
    }

    private MockHttpServletResponse run(MockHttpServletRequest req) throws Exception {
        MockHttpServletResponse resp = new MockHttpServletResponse();
        filter.doFilter(req, resp, chain);
        return resp;
    }

    @Test
    void aValidToken_passes_andCarriesTheCallersIdentity() throws Exception {
        MockHttpServletRequest req = post(tokens.token(c -> { }));

        run(req);

        verify(chain).doFilter(any(), any());
        assertThat(req.getAttribute(NativeMcpEndpointFilter.WORKSPACE_ATTR)).isEqualTo("ws-1");
        assertThat(req.getAttribute(NativeMcpEndpointFilter.AUTH_METHOD_ATTR)).isEqualTo("oauth");
        assertThat(req.getAttribute(NativeMcpEndpointFilter.AUTH_ISSUER_ATTR)).isEqualTo(OAuthTestTokens.ISSUER_A);
        assertThat(req.getAttribute(NativeMcpEndpointFilter.SCOPES_ATTR)).isEqualTo(List.of("mcp:read", "mcp:call"));
    }

    @Test
    void anApiKey_stillPasses() throws Exception {
        MockHttpServletRequest req = post(rawKey);

        run(req);

        verify(chain).doFilter(any(), any());
        assertThat(req.getAttribute(NativeMcpEndpointFilter.AUTH_METHOD_ATTR)).isEqualTo("api_key");
    }

    @Test
    void noCredential_is401_withTheResourceMetadataChallenge() throws Exception {
        MockHttpServletResponse resp = run(post(null));

        assertThat(resp.getStatus()).isEqualTo(401);
        assertThat(resp.getHeader("WWW-Authenticate")).isEqualTo(
                "Bearer resource_metadata=\"https://gateway.example.com/.well-known/oauth-protected-resource/mcp\", "
                        + "scope=\"mcp:read mcp:call\"");
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    void aTokenForAnotherResource_is401InvalidToken() throws Exception {
        MockHttpServletResponse resp = run(post(tokens.token(c -> c.audience("https://elsewhere.example.com"))));

        assertThat(resp.getStatus()).isEqualTo(401);
        assertThat(resp.getHeader("WWW-Authenticate")).contains("error=\"invalid_token\"");
        assertThat(resp.getContentAsString()).contains("not issued for this resource");
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    void aTokenFromAnUntrustedIssuer_is401() throws Exception {
        MockHttpServletResponse resp = run(post(tokens.token(c -> c.issuer("https://evil.example.com"))));

        assertThat(resp.getStatus()).isEqualTo(401);
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    void anExpiredToken_is401() throws Exception {
        MockHttpServletResponse resp = run(post(tokens.token(c -> c.expirationTime(
                java.util.Date.from(java.time.Instant.now().minusSeconds(3600))))));

        assertThat(resp.getStatus()).isEqualTo(401);
        assertThat(resp.getContentAsString()).contains("expired");
    }

    @Test
    void aTokenInTheQueryString_is400_andIsNeverUsed() throws Exception {
        String token = tokens.token(c -> { });
        MockHttpServletRequest req = post(null);
        req.setQueryString("access_token=" + token);
        req.addParameter("access_token", token);

        MockHttpServletResponse resp = run(req);

        assertThat(resp.getStatus()).isEqualTo(400);
        assertThat(resp.getContentAsString()).doesNotContain(token);
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    void theResponseBodyNeverEchoesTheToken() throws Exception {
        String token = tokens.token(c -> c.audience("https://elsewhere.example.com"));

        MockHttpServletResponse resp = run(post(token));

        assertThat(resp.getContentAsString()).doesNotContain(token.split("\\.")[2]);
        assertThat(resp.getHeader("WWW-Authenticate")).doesNotContain(token.split("\\.")[2]);
    }
}
