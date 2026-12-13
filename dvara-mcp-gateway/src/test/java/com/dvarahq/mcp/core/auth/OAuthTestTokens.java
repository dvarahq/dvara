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

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Two authorization servers with their own RSA keys, and tokens signed by either. */
public final class OAuthTestTokens {

    public static final String ISSUER_A = "https://as-a.example.com";
    public static final String ISSUER_B = "https://as-b.example.com/tenant1";
    public static final String RESOURCE = "https://gateway.example.com/mcp";

    public final RSAKey keyA;
    public final RSAKey keyB;

    public OAuthTestTokens() {
        try {
            keyA = new RSAKeyGenerator(2048).keyID("a-1").generate();
            keyB = new RSAKeyGenerator(2048).keyID("b-1").generate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public McpOAuthProperties properties() {
        McpOAuthProperties p = new McpOAuthProperties();
        p.setEnabled(true);
        p.setResource(RESOURCE);
        McpOAuthProperties.AuthorizationServer a = new McpOAuthProperties.AuthorizationServer();
        a.setIssuer(ISSUER_A);
        a.setJwkSetUri("https://as-a.example.com/jwks");
        McpOAuthProperties.AuthorizationServer b = new McpOAuthProperties.AuthorizationServer();
        b.setIssuer(ISSUER_B);
        b.setJwkSetUri("https://as-b.example.com/jwks");
        b.setWorkspace("ws-bound");
        p.setAuthorizationServers(List.of(a, b));
        return p;
    }

    /** Each issuer's public keys, as its JWKS endpoint would serve them. */
    public McpAccessTokenValidator.KeySourceProvider keys() {
        return server -> {
            RSAKey key = server.getIssuer().equals(ISSUER_A) ? keyA : keyB;
            JWKSource<SecurityContext> source = new ImmutableJWKSet<>(new JWKSet(key.toPublicJWK()));
            return source;
        };
    }

    public McpAccessTokenValidator validator() {
        return new McpAccessTokenValidator(properties(), keys());
    }

    /** A token from issuer A for the gateway, workspace ws-1, scopes mcp:read and mcp:call. */
    public JWTClaimsSet.Builder claims() {
        Instant now = Instant.now();
        return new JWTClaimsSet.Builder()
                .issuer(ISSUER_A)
                .subject("alice")
                .audience(RESOURCE)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(600)))
                .claim("dvara_workspace", "ws-1")
                .claim("client_id", "https://client.example.com/metadata.json")
                .claim("scope", "mcp:read mcp:call");
    }

    public String token(Consumer<JWTClaimsSet.Builder> customise) {
        return sign(keyA, customise);
    }

    public String sign(RSAKey key, Consumer<JWTClaimsSet.Builder> customise) {
        JWTClaimsSet.Builder builder = claims();
        customise.accept(builder);
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID())
                    .type(new JOSEObjectType("at+jwt")).build(), builder.build());
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public String hmacToken(Consumer<JWTClaimsSet.Builder> customise) {
        JWTClaimsSet.Builder builder = claims();
        customise.accept(builder);
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), builder.build());
            jwt.sign(new MACSigner("0123456789abcdef0123456789abcdef".getBytes()));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public String unsignedToken() {
        return new PlainJWT(claims().build()).serialize();
    }

    public static Map<String, Object> asMetadata(String issuer) {
        return Map.of("issuer", issuer, "jwks_uri", issuer + "/jwks",
                "code_challenge_methods_supported", List.of("S256"));
    }
}
