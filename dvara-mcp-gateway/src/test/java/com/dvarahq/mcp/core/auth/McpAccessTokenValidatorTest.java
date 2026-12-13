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

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What a resource server must refuse under MCP 2026-07-28. One accepted token, then one test per
 * check with a token that fails only that check.
 */
class McpAccessTokenValidatorTest {

    private final OAuthTestTokens tokens = new OAuthTestTokens();
    private final McpAccessTokenValidator validator = tokens.validator();

    @Test
    void aTokenForThisResourceFromATrustedIssuerIsAccepted() {
        var validated = validator.validate(tokens.token(c -> { }));

        assertThat(validated.issuer()).isEqualTo(OAuthTestTokens.ISSUER_A);
        assertThat(validated.subject()).isEqualTo("alice");
        assertThat(validated.workspaceId()).isEqualTo("ws-1");
        assertThat(validated.scopes()).containsExactly("mcp:read", "mcp:call");
    }

    @Test
    void wrongIssuer_isRefused() {
        String token = tokens.token(c -> c.issuer("https://evil.example.com"));

        assertThatThrownBy(() -> validator.validate(token))
                .isInstanceOf(McpAccessTokenValidator.InvalidTokenException.class)
                .hasMessageContaining("issuer is not a trusted");
    }

    @Test
    void issuerComparison_isExact_noTrailingSlashOrCaseLeniency() {
        // RFC 9207 / MCP: simple string comparison. Each of these is a different issuer.
        for (String near : List.of(OAuthTestTokens.ISSUER_A + "/", "HTTPS://as-a.example.com",
                "https://AS-A.example.com", "https://as-a.example.com:443")) {
            String token = tokens.token(c -> c.issuer(near));
            assertThatThrownBy(() -> validator.validate(token))
                    .as(near)
                    .hasMessageContaining("issuer is not a trusted");
        }
    }

    @Test
    void aTokenForAnotherResource_isRefused() {
        String token = tokens.token(c -> c.audience("https://other-api.example.com"));

        assertThatThrownBy(() -> validator.validate(token))
                .hasMessageContaining("not issued for this resource");
    }

    @Test
    void aTokenWithNoAudience_isRefused() {
        String token = tokens.token(c -> c.audience((String) null));

        assertThatThrownBy(() -> validator.validate(token))
                .hasMessageContaining("not issued for this resource");
    }

    @Test
    void anAudienceOnASiblingPath_isRefused() {
        String token = tokens.token(c -> c.audience("https://gateway.example.com/mcp-admin"));

        assertThatThrownBy(() -> validator.validate(token)).hasMessageContaining("not issued for this resource");
    }

    @Test
    void theAudienceMayUseUppercaseSchemeAndHostOrATrailingSlash() {
        // The specification asks servers to accept uppercase scheme and host; a trailing slash is the same resource.
        assertThat(validator.validate(tokens.token(c -> c.audience("HTTPS://Gateway.Example.com/mcp"))))
                .isNotNull();
        assertThat(validator.validate(tokens.token(c -> c.audience(List.of("other", OAuthTestTokens.RESOURCE + "/")))))
                .isNotNull();
    }

    @Test
    void aTokenSignedByAnotherIssuersKey_isRefused_soCredentialsAreBoundToTheirIssuer() {
        // Signed with B's key but claiming A: A's keys do not verify it.
        String token = tokens.sign(tokens.keyB, c -> { });

        assertThatThrownBy(() -> validator.validate(token))
                .hasMessageContaining("signature did not verify");
    }

    @Test
    void expiredToken_isRefused() {
        String token = tokens.token(c -> c.expirationTime(Date.from(Instant.now().minusSeconds(3600))));

        assertThatThrownBy(() -> validator.validate(token)).hasMessageContaining("expired");
    }

    @Test
    void aTokenWithoutExp_isRefused() {
        String token = tokens.token(c -> c.expirationTime(null));

        assertThatThrownBy(() -> validator.validate(token)).hasMessageContaining("claims are not acceptable");
    }

    @Test
    void aTokenNotYetValid_isRefused() {
        String token = tokens.token(c -> c.notBeforeTime(Date.from(Instant.now().plusSeconds(3600))));

        assertThatThrownBy(() -> validator.validate(token)).hasMessageContaining("claims are not acceptable");
    }

    @Test
    void aTokenWithoutSubject_isRefused() {
        String token = tokens.token(c -> c.subject(null));

        assertThatThrownBy(() -> validator.validate(token)).hasMessageContaining("claims are not acceptable");
    }

    @Test
    void anUnsignedToken_isRefused() {
        assertThatThrownBy(() -> validator.validate(tokens.unsignedToken()))
                .hasMessageContaining("must be a signed JWT");
    }

    @Test
    void anHmacToken_isRefused_evenWithAValidIssuerAndAudience() {
        assertThatThrownBy(() -> validator.validate(tokens.hmacToken(c -> { })))
                .hasMessageContaining("algorithm HS256 is not accepted");
    }

    @Test
    void aTamperedToken_isRefused() {
        String token = tokens.token(c -> { });
        String[] parts = token.split("\\.");
        String forged = parts[0] + "." + tokens.token(c -> c.claim("dvara_workspace", "ws-other")).split("\\.")[1]
                + "." + parts[2];

        assertThatThrownBy(() -> validator.validate(forged)).hasMessageContaining("signature did not verify");
    }

    @Test
    void aTokenNamingNoWorkspace_isRefused() {
        String token = tokens.token(c -> c.claim("dvara_workspace", null));

        assertThatThrownBy(() -> validator.validate(token)).hasMessageContaining("names no workspace");
    }

    @Test
    void anIssuerBoundToAWorkspace_usesIt_andRefusesATokenNamingAnother() {
        String bound = tokens.sign(tokens.keyB, c -> c.issuer(OAuthTestTokens.ISSUER_B).claim("dvara_workspace", null));
        assertThat(validator.validate(bound).workspaceId()).isEqualTo("ws-bound");

        String other = tokens.sign(tokens.keyB, c -> c.issuer(OAuthTestTokens.ISSUER_B));
        assertThatThrownBy(() -> validator.validate(other)).hasMessageContaining("not bound to");
    }

    @Test
    void scpClaimsAreReadAsScopes() {
        var validated = validator.validate(tokens.token(c -> c.claim("scope", null).claim("scp", List.of("mcp:read"))));

        assertThat(validated.scopes()).containsExactly("mcp:read");
    }

    @Test
    void refusalMessagesNeverContainTheToken() {
        String token = tokens.token(c -> c.audience("https://other.example.com"));
        try {
            validator.validate(token);
        } catch (McpAccessTokenValidator.InvalidTokenException e) {
            assertThat(e.getMessage()).doesNotContain(token).doesNotContain(token.split("\\.")[2]);
        }
    }

    @Test
    void anUnreachableIssuerIsRetriedAfterABackoff_notOnEveryForgedToken() {
        AtomicInteger attempts = new AtomicInteger();
        var failing = new McpAccessTokenValidator(tokens.properties(), server -> {
            attempts.incrementAndGet();
            throw new AuthorizationServerMetadataResolver.DiscoveryException("down");
        });
        String token = tokens.token(c -> { });

        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> failing.validate(token)).hasMessageContaining("not reachable");
        }
        assertThat(attempts).hasValue(1);
    }

    @Test
    void jwtShapeDetection() {
        assertThat(McpAccessTokenValidator.looksLikeJwt(tokens.token(c -> { }))).isTrue();
        assertThat(McpAccessTokenValidator.looksLikeJwt("gw_abc.def.ghi")).isFalse();
        assertThat(McpAccessTokenValidator.looksLikeJwt("dvara-api-key-without-dots")).isFalse();
        assertThat(McpAccessTokenValidator.looksLikeJwt(null)).isFalse();
    }
}
