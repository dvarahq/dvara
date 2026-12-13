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

import com.dvarahq.gateway.core.auth.ServiceTokenVerifier;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Which tokens are service callers. The control plane's service token for an agent runtime is,
 * from an issuer with {@code service-tokens} on, in the workspace it names, with its scopes and calling agent; an
 * identity provider's listed client is, by its client-credentials token, with the entry's workspace, scopes and agent.
 * A user's token is not (not even one carrying the client's {@code azp}), and a service token is never a user.
 */
class McpServiceTokenVerifierTest {

    private static final String CONTROL_PLANE = "http://localhost:8090";
    private static final String BANK_IDP = "http://localhost:8180/realms/bank";

    private ECKey key;
    private McpOAuthProperties.AuthorizationServer controlPlane;
    private McpOAuthProperties.AuthorizationServer bank;
    private McpUserTokenVerifier users;
    private ServiceTokenVerifier services;

    @BeforeEach
    void setUp() throws Exception {
        key = new ECKeyGenerator(Curve.P_256).keyID("k-1").generate();
        controlPlane = new McpOAuthProperties.AuthorizationServer();
        controlPlane.setIssuer(CONTROL_PLANE);
        controlPlane.setAudiences(new java.util.ArrayList<>(List.of("gateway")));
        controlPlane.setServiceTokens(true);
        bank = new McpOAuthProperties.AuthorizationServer();
        bank.setIssuer(BANK_IDP);
        bank.setAudiences(new java.util.ArrayList<>(List.of("gateway")));
        McpOAuthProperties.ServiceClient assistant = new McpOAuthProperties.ServiceClient();
        assistant.setClientId("bank-assistant");
        assistant.setWorkspace("retail-lending");
        assistant.setScopes(new java.util.ArrayList<>(List.of("a2a:send", "a2a:read")));
        assistant.setAgent("bank-assistant");
        bank.setServiceClients(new java.util.ArrayList<>(List.of(assistant)));
        McpOAuthProperties props = new McpOAuthProperties();
        props.setAuthorizationServers(List.of(controlPlane, bank));
        var validator = new McpAccessTokenValidator(props, s -> new ImmutableJWKSet<>(new JWKSet(key.toPublicJWK())));
        validator.setUserTokenOnlyIssuers(List.of(CONTROL_PLANE, BANK_IDP));
        users = new McpUserTokenVerifier(validator, "groups");
        services = users.services();
    }

    @Test
    void a1_controlPlanesServiceTokenIsTheCaller_inItsWorkspace_withItsScopesAndAgent() throws Exception {
        String token = token(CONTROL_PLANE, "agents:aw-bank-1", "gateway", c -> c.claim("dvara_principal", "service")
                .claim("workspace", "retail-lending").claim("scope", "mcp:read mcp:call:crm/get_lead")
                .claim("azp", "agent:loan-onboarding").claim("dvara_agent_caller", "loan-onboarding"));

        var outcome = services.check(token);
        assertThat(outcome).isInstanceOf(ServiceTokenVerifier.Service.class);
        var caller = ((ServiceTokenVerifier.Service) outcome).caller();
        assertThat(caller.workspaceId()).isEqualTo("retail-lending");
        assertThat(caller.subject()).isEqualTo("agents:aw-bank-1");
        assertThat(caller.principal()).isEqualTo("service:agents:aw-bank-1");
        assertThat(caller.scopes()).containsExactly("mcp:read", "mcp:call:crm/get_lead");
        assertThat(caller.agentId()).isEqualTo("loan-onboarding");
        assertThat(caller.clientId()).isEqualTo("agent:loan-onboarding");
        assertThat(caller.controlPlaneIssued()).isTrue();
        assertThat(users.check(token)).as("never a user").isInstanceOf(UserTokenVerifier.NoUser.class);

        McpCallerAuthenticator authenticator = new McpCallerAuthenticator(org.mockito.Mockito.mock(
                com.dvarahq.core.apikey.ApiKeyRepository.class));
        authenticator.setServiceTokens(services);
        assertThat(authenticator.authenticate(token)).isInstanceOfSatisfying(McpAuthOutcome.Authenticated.class,
                accepted -> assertThat(accepted.caller().runtimeCatalogueDiscovery()).isFalse());
        String discoveryToken = token(CONTROL_PLANE, "agents:aw-bank-1", "gateway",
                c -> c.claim("dvara_principal", "service").claim("workspace", "retail-lending")
                        .claim("scope", "mcp:read"));
        assertThat(authenticator.authenticate(discoveryToken)).isInstanceOfSatisfying(
                McpAuthOutcome.Authenticated.class,
                accepted -> assertThat(accepted.caller().runtimeCatalogueDiscovery()).isTrue());
    }

    @Test
    void a1_refused_whenTheIssuerTakesNoServiceTokens_noWorkspace_anotherAudience_orExpired() throws Exception {
        Consumer<JWTClaimsSet.Builder> service = c -> c.claim("dvara_principal", "service")
                .claim("workspace", "retail-lending").claim("scope", "mcp:read");
        controlPlane.setServiceTokens(false);
        assertThat(services.check(token(CONTROL_PLANE, "agents:aw-1", "gateway", service)))
                .isInstanceOfSatisfying(ServiceTokenVerifier.Refused.class,
                        r -> assertThat(r.reason()).contains("service-tokens is off"));
        controlPlane.setServiceTokens(true);
        assertThat(services.check(token(CONTROL_PLANE, "agents:aw-1", "gateway",
                c -> c.claim("dvara_principal", "service"))))
                .isInstanceOfSatisfying(ServiceTokenVerifier.Refused.class,
                        r -> assertThat(r.reason()).contains("no workspace"));
        assertThat(services.check(token(CONTROL_PLANE, "agents:aw-1", "agents", service)))
                .isInstanceOfSatisfying(ServiceTokenVerifier.Refused.class,
                        r -> assertThat(r.reason()).contains("not issued for this gateway"));
        assertThat(services.check(token(CONTROL_PLANE, "agents:aw-1", "gateway", service, Instant.now().minusSeconds(900))))
                .isInstanceOf(ServiceTokenVerifier.Refused.class);
    }

    @Test
    void aUsersTokenOrAnApiKeyIsNotAServiceCaller() throws Exception {
        assertThat(services.check(token(CONTROL_PLANE, "u-priya", "gateway", c -> c.claim("workspace", "retail-lending"))))
                .isInstanceOf(ServiceTokenVerifier.NotService.class);
        assertThat(services.check("gw_0123456789abcdef0123456789abcdef01234567"))
                .isInstanceOf(ServiceTokenVerifier.NotService.class);
        assertThat(services.check(token("https://elsewhere.example", "x", "gateway", c -> { })))
                .isInstanceOf(ServiceTokenVerifier.NotService.class);
    }

    @Test
    void a4_anIdentityProvidersListedClientIsTheCaller_byItsClientCredentialsToken() throws Exception {
        // Keycloak 26: client_id claim on a client-credentials token
        var keycloak = services.check(token(BANK_IDP, "8f1c-service-account", "gateway",
                c -> c.claim("client_id", "bank-assistant").claim("azp", "bank-assistant")));
        assertThat(keycloak).isInstanceOfSatisfying(ServiceTokenVerifier.Service.class, s -> {
            assertThat(s.caller().workspaceId()).isEqualTo("retail-lending");
            assertThat(s.caller().scopes()).containsExactly("a2a:send", "a2a:read");
            assertThat(s.caller().agentId()).isEqualTo("bank-assistant");
            assertThat(s.caller().clientId()).isEqualTo("bank-assistant");
            assertThat(s.caller().controlPlaneIssued()).isFalse();
        });
        // Okta: sub is the client id
        assertThat(services.check(token(BANK_IDP, "bank-assistant", "gateway", c -> c.claim("cid", "bank-assistant"))))
                .isInstanceOf(ServiceTokenVerifier.Service.class);
        // Priya's own token from the same app carries azp, and is a user, not the client.
        String priya = token(BANK_IDP, "kc-priya", "gateway", c -> c.claim("azp", "bank-assistant")
                .claim("email", "priya@bank.example"));
        assertThat(services.check(priya)).isInstanceOf(ServiceTokenVerifier.NotService.class);
        assertThat(users.check(priya)).isInstanceOf(UserTokenVerifier.Verified.class);
        // Another client of the provider: not listed.
        assertThat(services.check(token(BANK_IDP, "other-app", "gateway", c -> c.claim("client_id", "other-app"))))
                .isInstanceOf(ServiceTokenVerifier.NotService.class);

        String spoofedRuntime = token(BANK_IDP, "agents:x", "gateway",
                c -> c.claim("client_id", "bank-assistant"));
        McpCallerAuthenticator authenticator = new McpCallerAuthenticator(org.mockito.Mockito.mock(
                com.dvarahq.core.apikey.ApiKeyRepository.class));
        authenticator.setServiceTokens(services);
        assertThat(authenticator.authenticate(spoofedRuntime)).isInstanceOfSatisfying(
                McpAuthOutcome.Authenticated.class,
                accepted -> assertThat(accepted.caller().runtimeCatalogueDiscovery()).isFalse());
    }

    @Test
    void theSettingsBindFromEnvironmentVariables() {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, Map.of(
                        "DVARA_USERTOKENS_ISSUERS_0_ISSUER", CONTROL_PLANE,
                        "DVARA_USERTOKENS_ISSUERS_0_SERVICETOKENS", "true",
                        "DVARA_USERTOKENS_ISSUERS_1_ISSUER", BANK_IDP,
                        "DVARA_USERTOKENS_ISSUERS_1_SERVICECLIENTS_0_CLIENTID", "bank-assistant",
                        "DVARA_USERTOKENS_ISSUERS_1_SERVICECLIENTS_0_WORKSPACE", "retail-lending",
                        "DVARA_USERTOKENS_ISSUERS_1_SERVICECLIENTS_0_SCOPES_0", "a2a:send",
                        "DVARA_USERTOKENS_ISSUERS_1_SERVICECLIENTS_0_AGENT", "bank-assistant")));
        ConfigurationPropertySources.attach(env);
        var issuers = Binder.get(env).bind("dvara.user-tokens", McpUserTokenVerifier.Issuers.class).get().getIssuers();
        assertThat(issuers.get(0).isServiceTokens()).isTrue();
        assertThat(issuers.get(1).getServiceClients()).singleElement().satisfies(c -> {
            assertThat(c.getClientId()).isEqualTo("bank-assistant");
            assertThat(c.getWorkspace()).isEqualTo("retail-lending");
            assertThat(c.getScopes()).containsExactly("a2a:send");
            assertThat(c.getAgent()).isEqualTo("bank-assistant");
        });
    }

    private String token(String iss, String sub, String aud, Consumer<JWTClaimsSet.Builder> claims) throws Exception {
        return token(iss, sub, aud, claims, Instant.now().plusSeconds(300));
    }

    private String token(String iss, String sub, String aud, Consumer<JWTClaimsSet.Builder> claims, Instant exp)
            throws Exception {
        JWTClaimsSet.Builder b = new JWTClaimsSet.Builder().issuer(iss).subject(sub).audience(aud)
                .issueTime(Date.from(exp.minusSeconds(300))).expirationTime(Date.from(exp));
        claims.accept(b);
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.getKeyID()).build(),
                b.build());
        jwt.sign(new ECDSASigner(key));
        return jwt.serialize();
    }
}
