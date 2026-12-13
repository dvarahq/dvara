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

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.mcp.core.auth.McpAccessTokenValidator;
import com.dvarahq.mcp.core.auth.McpCallerAuthenticator;
import com.dvarahq.mcp.core.auth.McpOAuthProperties;
import com.dvarahq.mcp.core.auth.OAuthTestTokens;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The governance chain's auth filter with OAuth on: identity, challenges, passthrough, logs. */
class McpAuthFilterOAuthTest {

    private final OAuthTestTokens tokens = new OAuthTestTokens();
    private McpAuthFilter filter;
    private final AtomicReference<McpRequest> reached = new AtomicReference<>();
    private final McpFilterChain chain = req -> {
        reached.set(req);
        return McpResponse.builder().httpStatus(200).body(Map.of("ok", true)).build();
    };
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void setUp() {
        ApiKeyRepository apiKeys = mock(ApiKeyRepository.class);
        when(apiKeys.findByKeyHash(any())).thenReturn(Optional.empty());
        McpOAuthProperties properties = tokens.properties();
        filter = new McpAuthFilter(new McpCallerAuthenticator(apiKeys, properties,
                new McpAccessTokenValidator(properties, tokens.keys())));
        logs = new ListAppender<>();
        logs.start();
        ((Logger) LoggerFactory.getLogger(McpAuthFilter.class)).addAppender(logs);
    }

    @AfterEach
    void detach() {
        ((Logger) LoggerFactory.getLogger(McpAuthFilter.class)).detachAppender(logs);
    }

    @Test
    void aValidToken_stampsTheCallersIdentityOnTheRequest() {
        McpRequest request = McpRequest.builder().apiKey(tokens.token(c -> { })).operation("tools/call").build();

        McpResponse response = filter.filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(reached.get().getWorkspaceId()).isEqualTo("ws-1");
        assertThat(reached.get().getUserId()).isEqualTo("alice");
        assertThat(reached.get().getAuthMethod()).isEqualTo("oauth");
        assertThat(reached.get().getAuthIssuer()).isEqualTo(OAuthTestTokens.ISSUER_A);
        assertThat(reached.get().getApiKeyId()).isNull();
    }

    @Test
    void aTokenForAnotherResource_is401_withAWwwAuthenticateChallenge_andNeverReachesTheChain() {
        McpResponse response = filter.filter(McpRequest.builder()
                .apiKey(tokens.token(c -> c.audience("https://other.example.com"))).operation("tools/call").build(), chain);

        assertThat(response.getHttpStatus()).isEqualTo(401);
        assertThat(response.getErrorCode()).isEqualTo("MCP_TOKEN_INVALID");
        assertThat(response.getHeaders()).containsKey("WWW-Authenticate");
        assertThat(response.getHeaders().get("WWW-Authenticate")).contains("error=\"invalid_token\"");
        assertThat(reached.get()).isNull();
    }

    @Test
    void aWrongIssuer_isRefused() {
        McpResponse response = filter.filter(McpRequest.builder()
                .apiKey(tokens.token(c -> c.issuer("https://evil.example.com"))).operation("tools/call").build(), chain);

        assertThat(response.getHttpStatus()).isEqualTo(401);
        assertThat(reached.get()).isNull();
    }

    @Test
    void aTokenMissingTheScope_is403_insufficientScope() {
        McpResponse response = filter.filter(McpRequest.builder()
                .apiKey(tokens.token(c -> c.claim("scope", "mcp:read"))).operation("tools/call").build(), chain);

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("MCP_SCOPE_DENIED");
        assertThat(response.getHeaders().get("WWW-Authenticate"))
                .contains("error=\"insufficient_scope\"").contains("scope=\"mcp:call\"");
    }

    @Test
    void theGatewayCredential_mayNotBeForwardedAsTheDelegatedToken() {
        String token = tokens.token(c -> { });

        McpResponse response = filter.filter(McpRequest.builder().apiKey(token).delegatedToken(token)
                .operation("tools/call").build(), chain);

        assertThat(response.getHttpStatus()).isEqualTo(400);
        assertThat(response.getErrorCode()).isEqualTo("MCP_TOKEN_PASSTHROUGH");
        assertThat(reached.get()).isNull();
    }

    @Test
    void aDifferentDelegatedToken_isStillAllowed() {
        McpResponse response = filter.filter(McpRequest.builder().apiKey(tokens.token(c -> { }))
                .delegatedToken("ghp_upstream-token").operation("tools/call").build(), chain);

        assertThat(response.getHttpStatus()).isEqualTo(200);
    }

    @Test
    void noRefusalLogsTheToken() {
        String wrongAudience = tokens.token(c -> c.audience("https://other.example.com"));
        String wrongScope = tokens.token(c -> c.claim("scope", "mcp:read"));
        String passthrough = tokens.token(c -> { });

        filter.filter(McpRequest.builder().apiKey(wrongAudience).operation("tools/call").build(), chain);
        filter.filter(McpRequest.builder().apiKey(wrongScope).operation("tools/call").build(), chain);
        filter.filter(McpRequest.builder().apiKey(passthrough).delegatedToken(passthrough)
                .operation("tools/call").build(), chain);

        assertThat(logs.list).isNotEmpty();
        for (ILoggingEvent event : logs.list) {
            for (String token : new String[]{wrongAudience, wrongScope, passthrough}) {
                assertThat(event.getFormattedMessage()).doesNotContain(token.split("\\.")[2]);
            }
        }
    }
}
