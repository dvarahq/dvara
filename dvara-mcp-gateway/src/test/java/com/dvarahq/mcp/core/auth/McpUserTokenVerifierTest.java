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

import com.dvarahq.gateway.core.auth.UserTokenVerifier;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A user's token is checked against the trusted issuers' keys, with no audience check, and gives the
 * subject, email and groups; a token from another key, an untrusted issuer or past its expiry gives no user. And the
 * documented env vars for {@code dvara.user-tokens.issuers} bind.
 */
class McpUserTokenVerifierTest {

    private static final String CONTROL_PLANE = "http://localhost:8000";

    @Test
    void aTrustedUsersTokenGivesItsSubjectEmailAndGroups_whateverItsAudience() throws Exception {
        ECKey key = new ECKeyGenerator(Curve.P_256).keyID("fd-1").generate();
        UserTokenVerifier verifier = verifier(key);

        var user = verifier.verify(token(key, CONTROL_PLANE, "u-priya", Instant.now().plusSeconds(120))).orElseThrow();

        assertThat(user.subject()).isEqualTo("u-priya");
        assertThat(user.email()).isEqualTo("priya@bank.example");
        assertThat(user.groups()).containsExactly("lending-officers", "default-team");
        assertThat(user.issuer()).isEqualTo(CONTROL_PLANE);
    }

    @Test
    void anotherKeyAnUntrustedIssuerOrAnExpiredTokenGivesNoUser() throws Exception {
        ECKey key = new ECKeyGenerator(Curve.P_256).keyID("fd-1").generate();
        ECKey other = new ECKeyGenerator(Curve.P_256).keyID("fd-1").generate();
        UserTokenVerifier verifier = verifier(key);

        assertThat(verifier.verify(token(other, CONTROL_PLANE, "u", Instant.now().plusSeconds(120)))).isEmpty();
        assertThat(verifier.verify(token(key, "https://evil.example", "u", Instant.now().plusSeconds(120))))
                .isEmpty();
        assertThat(verifier.verify(token(key, CONTROL_PLANE, "u", Instant.now().minusSeconds(600)))).isEmpty();
        assertThat(verifier.verify("not-a-jwt")).isEmpty();
        assertThat(verifier.verify(null)).isEmpty();
    }

    /** The audience rule: only the issuer's audiences; none configured refuses; an MCP server's resource counts. */
    @Test
    void theAudienceMustBeOneOfTheIssuers() throws Exception {
        ECKey key = new ECKeyGenerator(Curve.P_256).keyID("fd-1").generate();
        Instant soon = Instant.now().plusSeconds(120);

        assertThat(verifier(key).check(token(key, CONTROL_PLANE, "u", soon, "gateway", null)))
                .isInstanceOf(UserTokenVerifier.Verified.class);
        assertThat(verifier(key).check(token(key, CONTROL_PLANE, "u", soon, "mcp", null)))
                .isInstanceOf(UserTokenVerifier.WrongAudience.class);
        assertThat(verifier(key, List.of(), true, "https://gw.example/mcp")
                .check(token(key, CONTROL_PLANE, "u", soon, "https://gw.example/mcp", null)))
                .as("a user-token-only issuer with no audience: refused, the MCP resource does not count")
                .isInstanceOf(UserTokenVerifier.WrongAudience.class);
        // Okta, as the bank guide sets it up: an MCP authorization server, aud = the gateway's MCP address
        UserTokenVerifier okta = verifier(key, List.of(), false, "https://gw.example/mcp");
        var verified = okta.check(token(key, CONTROL_PLANE, "00u1", soon, "https://gw.example/mcp", "ws-retail"));
        assertThat(verified).isInstanceOf(UserTokenVerifier.Verified.class);
        var user = ((UserTokenVerifier.Verified) verified).user();
        assertThat(user.workspaceId()).isEqualTo("ws-retail");
        assertThat(user.fitsWorkspace("ws-retail")).isTrue();
        assertThat(user.fitsWorkspace("ws-other")).isFalse();
        assertThat(okta.check(token(key, CONTROL_PLANE, "00u1", soon, "api://other-app", null)))
                .isInstanceOf(UserTokenVerifier.WrongAudience.class);
    }

    @Test
    void theDocumentedEnvVarsBindTheIssuers() {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, Map.of(
                        "DVARA_USERTOKENS_ISSUERS_0_ISSUER", CONTROL_PLANE,
                        "DVARA_USERTOKENS_ISSUERS_0_JWKSETURI", "http://control-plane:8090/oauth2/jwks",
                        "DVARA_USERTOKENS_ISSUERS_0_AUDIENCES_0", "gateway")));
        ConfigurationPropertySources.attach(env);
        var issuers = Binder.get(env).bind("dvara.user-tokens", McpUserTokenVerifier.Issuers.class).get();
        assertThat(issuers.getIssuers()).singleElement().satisfies(s -> {
            assertThat(s.getIssuer()).isEqualTo(CONTROL_PLANE);
            assertThat(s.getJwkSetUri()).isEqualTo("http://control-plane:8090/oauth2/jwks");
            assertThat(s.getAudiences()).containsExactly("gateway");
        });
    }

    private static UserTokenVerifier verifier(ECKey key) {
        return verifier(key, List.of("gateway"), true, null);
    }

    /**
     * @param userTokenOnly a {@code dvara.user-tokens.issuers} entry (own audiences only) rather than an MCP server
     * @param resource      the MCP plane's resource, the default audience of an MCP server
     */
    private static UserTokenVerifier verifier(ECKey key, List<String> audiences, boolean userTokenOnly,
                                              String resource) {
        McpOAuthProperties props = new McpOAuthProperties();
        McpOAuthProperties.AuthorizationServer server = new McpOAuthProperties.AuthorizationServer();
        server.setIssuer(CONTROL_PLANE);
        server.setAudiences(new java.util.ArrayList<>(audiences));
        props.setAuthorizationServers(List.of(server));
        props.setResource(resource);
        props.setWorkspaceClaim("workspace_id");
        var validator = new McpAccessTokenValidator(props, s -> new ImmutableJWKSet<>(new JWKSet(key.toPublicJWK())));
        if (userTokenOnly) {
            validator.setUserTokenOnlyIssuers(List.of(CONTROL_PLANE));
        }
        return new McpUserTokenVerifier(validator, "groups");
    }

    private static String token(ECKey key, String iss, String sub, Instant exp) throws Exception {
        return token(key, iss, sub, exp, "gateway", null);
    }

    private static String token(ECKey key, String iss, String sub, Instant exp, String aud, String workspace)
            throws Exception {
        JWTClaimsSet.Builder b = new JWTClaimsSet.Builder();
        if (workspace != null) {
            b.claim("workspace_id", workspace);
        }
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.getKeyID()).build(),
                b.issuer(iss).subject(sub).audience(aud)
                        .claim("email", "Priya@Bank.example").claim("groups", List.of("lending-officers", "default-team"))
                        .issueTime(Date.from(exp.minusSeconds(300))).expirationTime(Date.from(exp)).build());
        jwt.sign(new ECDSASigner(key));
        return jwt.serialize();
    }
}
