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

import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.gateway.core.mcp.signin.McpIdentityProvider;
import com.dvarahq.gateway.core.mcp.signin.McpIdpPreset;
import com.dvarahq.gateway.core.mcp.signin.McpSignInSettings;
import com.dvarahq.gateway.core.mcp.signin.McpSignInSettingsRepository;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * A token shaped as each vendor issues it is accepted end to end: the provider comes from the control plane's
 * settings (filled by its preset), the keys are fetched over HTTP from a local JWK Set server, and the plane reads
 * the workspace, the scopes and the client the way that vendor writes them. Tokens a vendor issues for something
 * else, or in a shape the preset does not trust, are refused.
 *
 * <p>The claims follow each vendor's documented access token: Okta's custom authorization server ({@code cid},
 * {@code uid}, {@code scp} array), Entra ID v2 ({@code aud} the API's client id, {@code scp} a string, {@code roles}
 * for application permissions, {@code azp}, {@code oid}, a pairwise {@code sub}), Auth0 ({@code aud} an array with
 * userinfo, {@code scope}, {@code permissions}, a namespaced custom claim) and Keycloak ({@code realm_access.roles},
 * {@code azp}, {@code aud} an array with {@code account}).</p>
 */
class McpIdpTokenShapesTest {

    static final String RESOURCE = "https://gateway.example.com/mcp";
    static final String TENANT = "72f988bf-86f1-41af-91ab-2d7cd011db47";
    static final String API_APP = "6e74172b-be56-4843-9ff4-e66a39bb12e3";

    static RSAKey key;
    static HttpServer jwks;
    static String jwksUrl;
    static final AtomicInteger fetches = new AtomicInteger();

    @BeforeAll
    static void serveKeys() throws Exception {
        key = new RSAKeyGenerator(2048).keyID("vendor-1").generate();
        jwks = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] body = new JWKSet(key.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
        jwks.createContext("/keys", exchange -> {
            fetches.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        jwks.start();
        jwksUrl = "http://127.0.0.1:" + jwks.getAddress().getPort() + "/keys";
    }

    @AfterAll
    static void stop() {
        jwks.stop(0);
    }

    // ---- the providers, as their presets fill them; only the key address points at the local server ---------------

    static McpIdentityProvider okta() {
        return McpIdpPreset.OKTA.fill(Map.of("domain", "dvara.okta.com")).provider().toBuilder()
                .id("okta").name("Okta").jwkSetUri(jwksUrl).build();
    }

    static McpIdentityProvider entra() {
        return McpIdpPreset.ENTRA_ID.fill(Map.of("tenantId", TENANT, "apiClientId", API_APP)).provider().toBuilder()
                .id("entra").name("Entra").jwkSetUri(jwksUrl).workspace("ws-entra").build();
    }

    static McpIdentityProvider auth0() {
        return McpIdpPreset.AUTH0.fill(Map.of("domain", "dvara.us.auth0.com", "apiIdentifier", RESOURCE,
                "claimNamespace", "https://dvara.example.com/")).provider().toBuilder()
                .id("auth0").name("Auth0").jwkSetUri(jwksUrl).build();
    }

    static McpIdentityProvider keycloak() {
        return McpIdpPreset.KEYCLOAK.fill(Map.of("baseUrl", "https://sso.example.com", "realm", "dvara")).provider()
                .toBuilder().id("keycloak").name("Keycloak").jwkSetUri(jwksUrl).build();
    }

    /** The gateway as it runs with token sign-in on and no issuer of its own: every provider comes from the control plane. */
    static McpCallerAuthenticator gateway(McpIdentityProvider... providers) {
        McpOAuthProperties properties = new McpOAuthProperties();
        properties.setEnabled(true);
        properties.setResource(RESOURCE);
        properties.validate(true);
        McpSignInSettings settings = new McpSignInSettings(List.of(providers), null);
        McpManagedIdentityProviders managed = new McpManagedIdentityProviders(new McpSignInSettingsRepository() {
            @Override
            public Current current() {
                return new Current(settings, 1, null, null);
            }

            @Override
            public long save(McpSignInSettings s, String actor, long expected) {
                throw new UnsupportedOperationException();
            }
        });
        McpAccessTokenValidator validator = new McpAccessTokenValidator(properties, McpAccessTokenValidator.remoteKeys(
                properties, AuthorizationServerMetadataResolver.http(Duration.ofSeconds(2), true)));
        validator.setAdditionalServers(managed::authorizationServers);
        return new McpCallerAuthenticator(mock(ApiKeyRepository.class), properties, validator);
    }

    static String sign(JOSEObjectType typ, Consumer<JWTClaimsSet.Builder> claims) throws Exception {
        Instant now = Instant.now();
        JWTClaimsSet.Builder b = new JWTClaimsSet.Builder()
                .issueTime(Date.from(now)).notBeforeTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(3600)));
        claims.accept(b);
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("vendor-1").type(typ).build(),
                b.build());
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    static McpCaller accepted(McpCallerAuthenticator gateway, String token) {
        McpAuthOutcome outcome = gateway.authenticate(token);
        assertThat(outcome).as(outcome.toString()).isInstanceOf(McpAuthOutcome.Authenticated.class);
        return ((McpAuthOutcome.Authenticated) outcome).caller();
    }

    static McpAuthOutcome.Refused refused(McpCallerAuthenticator gateway, String token) {
        McpAuthOutcome outcome = gateway.authenticate(token);
        assertThat(outcome).as(outcome.toString()).isInstanceOf(McpAuthOutcome.Refused.class);
        return (McpAuthOutcome.Refused) outcome;
    }

    static void mayListAndCall(McpCallerAuthenticator gateway, McpCaller caller) {
        assertThat(gateway.authorize(caller, "tools/list")).isEmpty();
        assertThat(gateway.authorize(caller, "tools/call")).isEmpty();
    }

    // ---- Okta -----------------------------------------------------------------------------------------------------

    static String oktaToken(Consumer<JWTClaimsSet.Builder> more) throws Exception {
        return sign(JOSEObjectType.JWT, b -> {
            b.claim("ver", 1).jwtID("AT.uSWHzZrPxkjBhyKMOs4e2LTq")
                    .issuer("https://dvara.okta.com/oauth2/default").audience(RESOURCE)
                    .claim("cid", "0oa1b2c3d4e5f6g7h8i9").claim("uid", "00u1a2b3c4d5e6f7g8h9")
                    .claim("scp", List.of("mcp:read", "mcp:call")).claim("auth_time", 1730000000)
                    .subject("alice@example.com").claim("dvara_workspace", "ws-okta");
            more.accept(b);
        });
    }

    @Test
    void okta_aCustomAuthorizationServerToken_isAccepted() throws Exception {
        McpCallerAuthenticator gateway = gateway(okta());
        McpCaller caller = accepted(gateway, oktaToken(b -> { }));

        assertThat(caller.workspaceId()).isEqualTo("ws-okta");
        assertThat(caller.issuer()).isEqualTo("https://dvara.okta.com/oauth2/default");
        assertThat(caller.client().clientId()).isEqualTo("0oa1b2c3d4e5f6g7h8i9");
        assertThat(caller.claims()).containsEntry("uid", "00u1a2b3c4d5e6f7g8h9");
        mayListAndCall(gateway, caller);
        assertThat(gateway.authorizationServers()).containsExactly("https://dvara.okta.com/oauth2/default");
    }

    @Test
    void okta_aTokenForTheDefaultAudience_isRefused() throws Exception {
        assertThat(refused(gateway(okta()), oktaToken(b -> b.audience("api://default"))).message())
                .contains("was not issued for this resource");
    }

    @Test
    void okta_theOrgAuthorizationServer_isAnotherIssuer_andRefused() throws Exception {
        assertThat(refused(gateway(okta()), oktaToken(b -> b.issuer("https://dvara.okta.com"))).message())
                .contains("not a trusted authorization server");
    }

    // ---- Entra ID -------------------------------------------------------------------------------------------------

    static String entraToken(Consumer<JWTClaimsSet.Builder> more) throws Exception {
        return sign(JOSEObjectType.JWT, b -> {
            b.audience(API_APP).issuer("https://login.microsoftonline.com/" + TENANT + "/v2.0")
                    .claim("aio", "AWQAm/8YAAAA").claim("azp", "a1b2c3d4-0000-4000-8000-000000000001")
                    .claim("azpacr", "0").claim("name", "Alice Example")
                    .claim("oid", "00000000-0000-0000-66f3-3332eca7ea81")
                    .claim("preferred_username", "alice@example.com").claim("rh", "0.ARoAv4j5cvGGr0GRqy18")
                    .claim("scp", "MCP.Read MCP.Call").subject("AAAAAAAAAAAAAAAAAAAAAIkzqFVrSaSaFHy782bbtaQ")
                    .claim("tid", TENANT).claim("uti", "fqiBqXLPj0eQa82S-IYFAA").claim("ver", "2.0");
            more.accept(b);
        });
    }

    @Test
    void entra_aV2DelegatedToken_isAccepted_scpMappedToThePlanesScopes() throws Exception {
        McpCallerAuthenticator gateway = gateway(entra());
        McpCaller caller = accepted(gateway, entraToken(b -> { }));

        assertThat(caller.workspaceId()).isEqualTo("ws-entra");
        assertThat(caller.scopes()).containsExactly("mcp:read", "mcp:call");
        assertThat(caller.client().clientId()).isEqualTo("a1b2c3d4-0000-4000-8000-000000000001");
        assertThat(caller.claims()).containsEntry("oid", "00000000-0000-0000-66f3-3332eca7ea81");
        mayListAndCall(gateway, caller);
    }

    @Test
    void entra_anApplicationPermissionToken_readsRolesNotScp() throws Exception {
        McpCallerAuthenticator gateway = gateway(entra());
        McpCaller caller = accepted(gateway, entraToken(b -> b.claim("scp", null)
                .claim("roles", List.of("MCP.Call")).claim("idtyp", "app")));

        assertThat(caller.scopes()).containsExactly("mcp:call");
        assertThat(gateway.authorize(caller, "tools/call")).isEmpty();
        assertThat(gateway.authorize(caller, "tools/list")).as("MCP.Call grants calling, not listing").isPresent();
    }

    @Test
    void entra_aV1Token_fromStsWindowsNet_isRefused() throws Exception {
        assertThat(refused(gateway(entra()), entraToken(b -> b.issuer("https://sts.windows.net/" + TENANT + "/")
                .audience("api://" + API_APP).claim("ver", "1.0"))).message())
                .contains("not a trusted authorization server");
    }

    @Test
    void entra_aTokenForAnotherApi_isRefused() throws Exception {
        assertThat(refused(gateway(entra()), entraToken(b -> b.audience("00000003-0000-0000-c000-000000000000")))
                .message()).contains("was not issued for this resource");
    }

    // ---- Auth0 ----------------------------------------------------------------------------------------------------

    static String auth0Token(Consumer<JWTClaimsSet.Builder> more) throws Exception {
        return sign(JOSEObjectType.JWT, b -> {
            b.issuer("https://dvara.us.auth0.com/").subject("auth0|65f1e2d3c4b5a69788776655")
                    .audience(List.of(RESOURCE, "https://dvara.us.auth0.com/userinfo"))
                    .claim("azp", "q1W2e3R4t5Y6u7I8o9P0").claim("scope", "openid profile mcp:read")
                    .claim("permissions", List.of("mcp:call"))
                    .claim("https://dvara.example.com/dvara_workspace", "ws-auth0");
            more.accept(b);
        });
    }

    @Test
    void auth0_aCustomApiToken_withANamespacedClaim_isAccepted() throws Exception {
        McpCallerAuthenticator gateway = gateway(auth0());
        McpCaller caller = accepted(gateway, auth0Token(b -> { }));

        assertThat(caller.workspaceId()).isEqualTo("ws-auth0");
        assertThat(caller.scopes()).contains("mcp:read", "mcp:call");
        assertThat(caller.client().clientId()).isEqualTo("q1W2e3R4t5Y6u7I8o9P0");
        mayListAndCall(gateway, caller);
    }

    @Test
    void auth0_theIssuerWithoutItsSlash_isAnotherIssuer() throws Exception {
        assertThat(refused(gateway(auth0()), auth0Token(b -> b.issuer("https://dvara.us.auth0.com"))).message())
                .contains("not a trusted authorization server");
    }

    @Test
    void auth0_aTokenWithoutTheNamespacedClaim_namesNoWorkspace() throws Exception {
        assertThat(refused(gateway(auth0()), auth0Token(b -> b.claim("https://dvara.example.com/dvara_workspace", null)
                .claim("dvara_workspace", "ws-x"))).message())
                .contains("names no workspace").contains("https://dvara.example.com/dvara_workspace");
    }

    // ---- Keycloak -------------------------------------------------------------------------------------------------

    static String keycloakToken(Consumer<JWTClaimsSet.Builder> more) throws Exception {
        return sign(JOSEObjectType.JWT, b -> {
            b.jwtID("onrtac:3f0d7a52").issuer("https://sso.example.com/realms/dvara")
                    .audience(List.of(RESOURCE, "account")).subject("f2b1c3d4-5e6f-4a7b-8c9d-0e1f2a3b4c5d")
                    .claim("typ", "Bearer").claim("azp", "mcp-client").claim("sid", "8d7c6b5a")
                    .claim("scope", "openid profile email")
                    .claim("realm_access", Map.of("roles", List.of("mcp-read", "mcp-call", "offline_access")))
                    .claim("resource_access", Map.of("account", Map.of("roles", List.of("view-profile"))))
                    .claim("preferred_username", "alice").claim("dvara_workspace", "ws-kc");
            more.accept(b);
        });
    }

    @Test
    void keycloak_aRealmToken_rolesFromRealmAccess_isAccepted() throws Exception {
        McpCallerAuthenticator gateway = gateway(keycloak());
        McpCaller caller = accepted(gateway, keycloakToken(b -> { }));

        assertThat(caller.workspaceId()).isEqualTo("ws-kc");
        assertThat(caller.scopes()).contains("mcp:read", "mcp:call");
        assertThat(caller.client().clientId()).isEqualTo("mcp-client");
        mayListAndCall(gateway, caller);
    }

    @Test
    void keycloak_aTokenWithOnlyTheAccountAudience_isRefused() throws Exception {
        assertThat(refused(gateway(keycloak()), keycloakToken(b -> b.audience("account"))).message())
                .contains("was not issued for this resource");
    }

    @Test
    void keycloak_withoutTheRoles_theTokenMayDoNothingAScopeGoverns() throws Exception {
        McpCallerAuthenticator gateway = gateway(keycloak());
        McpCaller caller = accepted(gateway, keycloakToken(b -> b.claim("realm_access",
                Map.of("roles", List.of("offline_access")))));

        assertThat(gateway.authorize(caller, "tools/call")).isPresent();
    }

    // ---- across providers -----------------------------------------------------------------------------------------

    @Test
    void aProviderThatIsOff_acceptsNoToken() throws Exception {
        McpIdentityProvider off = okta().toBuilder().enabled(false).build();
        assertThat(refused(gateway(off, keycloak()), oktaToken(b -> { })).message())
                .contains("not a trusted authorization server");
    }

    @Test
    void theProvidersArriveAndLeaveWithTheSettings_eachTokenAsksAgain() throws Exception {
        List<McpIdentityProvider> providers = new ArrayList<>();
        McpOAuthProperties properties = new McpOAuthProperties();
        properties.setEnabled(true);
        properties.setResource(RESOURCE);
        McpManagedIdentityProviders managed = new McpManagedIdentityProviders(new McpSignInSettingsRepository() {
            @Override
            public Current current() {
                return new Current(new McpSignInSettings(List.copyOf(providers), null), 1, null, null);
            }

            @Override
            public long save(McpSignInSettings s, String actor, long expected) {
                throw new UnsupportedOperationException();
            }
        });
        McpAccessTokenValidator validator = new McpAccessTokenValidator(properties, McpAccessTokenValidator.remoteKeys(
                properties, AuthorizationServerMetadataResolver.http(Duration.ofSeconds(2), true)));
        validator.setAdditionalServers(managed::authorizationServers);
        McpCallerAuthenticator gateway = new McpCallerAuthenticator(mock(ApiKeyRepository.class), properties, validator);
        String token = oktaToken(b -> { });

        refused(gateway, token);
        providers.add(okta());
        accepted(gateway, token);
        providers.clear();
        refused(gateway, token);
    }

    @Test
    void anEnvironmentIssuer_stillWorks_andWinsOverASettingWithTheSameIssuer() throws Exception {
        McpOAuthProperties properties = new McpOAuthProperties();
        properties.setEnabled(true);
        properties.setResource(RESOURCE);
        McpOAuthProperties.AuthorizationServer env = new McpOAuthProperties.AuthorizationServer();
        env.setIssuer("https://dvara.okta.com/oauth2/default");
        env.setJwkSetUri(jwksUrl);
        env.setWorkspace("ws-env");
        properties.setAuthorizationServers(List.of(env));
        properties.validate();
        McpAccessTokenValidator validator = new McpAccessTokenValidator(properties, McpAccessTokenValidator.remoteKeys(
                properties, AuthorizationServerMetadataResolver.http(Duration.ofSeconds(2), true)));
        McpSignInSettings settings = new McpSignInSettings(List.of(okta()), null);
        validator.setAdditionalServers(() -> List.of(McpManagedIdentityProviders.toServer(settings.providers().get(0))));
        McpCallerAuthenticator gateway = new McpCallerAuthenticator(mock(ApiKeyRepository.class), properties, validator);

        McpCaller caller = accepted(gateway, oktaToken(b -> b.claim("dvara_workspace", null)));
        assertThat(caller.workspaceId()).isEqualTo("ws-env");
        assertThat(gateway.authorizationServers()).containsExactly("https://dvara.okta.com/oauth2/default");
    }

    @Test
    void withNoIssuerAnywhere_theEnvironmentStillRefusesToStart_unlessControlPlaneSuppliesThem() {
        McpOAuthProperties properties = new McpOAuthProperties();
        properties.setEnabled(true);
        properties.setResource(RESOURCE);
        assertThatThrownBy(properties::validate).hasMessageContaining("needs at least one issuer");
        properties.validate(true);
    }
}
