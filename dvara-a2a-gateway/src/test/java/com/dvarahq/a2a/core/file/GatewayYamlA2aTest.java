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
package com.dvarahq.a2a.core.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aAuthScheme;
import com.dvarahq.gateway.core.a2a.A2aPolicyStatus;
import com.dvarahq.gateway.core.a2a.card.A2aCardSigningKey;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The {@code a2a} section of gateway.yaml, read and checked. */
class GatewayYamlA2aTest {

    @TempDir
    Path dir;

    private static final String FULL = """
            a2a:
              agents:
                - agent_id: billing
                  workspace: acme
                  endpoint_url: https://billing.example.com/a2a
                  skills_allow_list: [refund]
                  auth_scheme: api_key
                  auth_mode: delegated
                  credential_ref: BILLING_KEY
                  tags: [finance]
                  allowed_users: {groups: [analysts]}
                - agent_id: notes
                  endpoint_url: https://notes.example.com/a2a
                  status: suspended
              policies:
                - name: no-refunds
                  workspace: acme
                  dsl: "rules: []"
                - name: draft-one
                  dsl: "rules: []"
                  status: draft
              key_bindings:
                - api_key_id: key-1
                  workspace: acme
                  agent_id: billing
                  may_start_chains: true
            """;

    private GatewayYamlA2a parse(String yaml) {
        return GatewayYamlA2a.parse(yaml, "gateway.yaml", dir);
    }

    @Test
    void theSectionIsRead() {
        GatewayYamlA2a a2a = parse(FULL);

        A2aAgent billing = a2a.agents().get(0);
        assertThat(billing.getId()).isEqualTo("acme:billing");
        assertThat(billing.getWorkspaceId()).isEqualTo("acme");
        assertThat(billing.getEndpointUrl()).isEqualTo("https://billing.example.com/a2a");
        assertThat(billing.getSkillsAllowList()).containsExactly("refund");
        assertThat(billing.getAuthScheme()).isEqualTo(A2aAuthScheme.API_KEY);
        assertThat(billing.getAuthMode()).isEqualTo(A2aAuthMode.DELEGATED);
        assertThat(billing.getCredentialRef()).isEqualTo("BILLING_KEY");
        assertThat(billing.getStatus()).isEqualTo(A2aAgentStatus.ACTIVE);
        assertThat(billing.getAllowedUsers()).isNotNull();
        assertThat(a2a.agents().get(1).getWorkspaceId()).isEqualTo("default");
        assertThat(a2a.agents().get(1).getStatus()).isEqualTo(A2aAgentStatus.SUSPENDED);

        assertThat(a2a.policies()).hasSize(2);
        assertThat(a2a.policies().get(0).getId()).isEqualTo("acme:no-refunds");
        assertThat(a2a.policies().get(0).getStatus()).isEqualTo(A2aPolicyStatus.ACTIVE);
        assertThat(a2a.policies().get(0).getVersion()).isEqualTo(1);
        assertThat(a2a.policies().get(1).getStatus()).isEqualTo(A2aPolicyStatus.DRAFT);

        assertThat(a2a.keyBindings()).singleElement().satisfies(b -> {
            assertThat(b.apiKeyId()).isEqualTo("key-1");
            assertThat(b.agentId()).isEqualTo("billing");
            assertThat(b.mayStartChains()).isTrue();
        });
    }

    @Test
    void noSectionIsNothing() {
        assertThat(parse("workspaces: []\n")).isEqualTo(GatewayYamlA2a.NONE);
        assertThat(GatewayYamlA2a.load(Map.of("DVARA_CONFIG_FILE", dir.resolve("missing.yaml").toString())::get))
                .isEqualTo(GatewayYamlA2a.NONE);
    }

    @Test
    void theEnvironmentIsReplacedFirst() throws Exception {
        Path file = dir.resolve("gateway.yaml");
        Files.writeString(file, """
                a2a:
                  agents:
                    - agent_id: billing
                      endpoint_url: ${BILLING_URL:-https://fallback.example/a2a}
                """);
        GatewayYamlA2a a2a = GatewayYamlA2a.load(Map.of("DVARA_CONFIG_FILE", file.toString())::get);
        assertThat(a2a.agents().get(0).getEndpointUrl()).isEqualTo("https://fallback.example/a2a");
    }

    @Test
    void everyMistakeIsNamed() {
        assertThatThrownBy(() -> parse("""
                a2a:
                  agent: []
                  agents:
                    - endpoint_url: https://x
                    - agent_id: a
                    - agent_id: b
                      endpoint_url: https://b
                      auth_mode: sometimes
                      colour: blue
                    - agent_id: b
                      endpoint_url: https://b
                  policies:
                    - dsl: "rules: []"
                    - name: p
                  key_bindings:
                    - api_key_id: k
                      agent_id: nobody
                    - agent_id: b
                """))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("a2a.agent: not a setting")
                .hasMessageContaining("a2a.agents[0].agent_id: required field is missing")
                .hasMessageContaining("a2a.agents[1].endpoint_url: required field is missing")
                .hasMessageContaining("a2a.agents[2].auth_mode: unsupported value 'sometimes'")
                .hasMessageContaining("a2a.agents[2].colour: not a setting")
                .hasMessageContaining("a2a.agents[3]: agent b is declared twice in workspace default")
                .hasMessageContaining("a2a.policies[0].name: required field is missing")
                .hasMessageContaining("a2a.policies[1].dsl: required field is missing")
                .hasMessageContaining("a2a.key_bindings[0].agent_id: no agent nobody in workspace default")
                .hasMessageContaining("a2a.key_bindings[1].api_key_id: required field is missing");
    }

    @Test
    void aSigningKeyIsReadFromTheFileItNames() throws Exception {
        ECKey jwk = new ECKeyGenerator(Curve.P_256).generate();
        Files.writeString(dir.resolve("card.jwk"), jwk.toJSONString());
        GatewayYamlA2a a2a = parse("""
                a2a:
                  card_signing_keys:
                    - private_key_file: card.jwk
                      kid: card-1
                """);
        GatewayYamlA2a.FileCardSigningKey key = a2a.cardSigningKeys().get(0);
        assertThat(key.key().kid()).isEqualTo("card-1");
        assertThat(key.key().status()).isEqualTo(A2aCardSigningKey.Status.ACTIVE);
        assertThat(key.key().encryptedPrivateKey()).isNull();
        assertThat(key.key().publicJwk()).doesNotContain("\"d\"");
        assertThat(key.privateKey().isPrivate()).isTrue();
        assertThat(key.toString()).doesNotContain(jwk.getD().toString());
    }

    @Test
    void aKeyWithNoIdTakesItsThumbprint() throws Exception {
        ECKey jwk = new ECKeyGenerator(Curve.P_256).generate();
        Files.writeString(dir.resolve("card.jwk"), jwk.toJSONString());
        GatewayYamlA2a a2a = parse("a2a:\n  card_signing_keys:\n    - private_key_file: card.jwk\n");
        assertThat(a2a.cardSigningKeys().get(0).key().kid()).isEqualTo(jwk.computeThumbprint().toString());
    }

    @Test
    void aKeyThatCannotSignStopsTheStart() throws Exception {
        ECKey p256 = new ECKeyGenerator(Curve.P_256).generate();
        Files.writeString(dir.resolve("public.jwk"), p256.toPublicJWK().toJSONString());
        Files.writeString(dir.resolve("p384.jwk"), new ECKeyGenerator(Curve.P_384).generate().toJSONString());
        Files.writeString(dir.resolve("junk.jwk"), "not a key");
        Files.writeString(dir.resolve("a.jwk"), new ECKeyGenerator(Curve.P_256).generate().toJSONString());
        Files.writeString(dir.resolve("b.jwk"), new ECKeyGenerator(Curve.P_256).generate().toJSONString());
        assertThatThrownBy(() -> parse("""
                a2a:
                  card_signing_keys:
                    - private_key_file: missing.jwk
                    - private_key_file: public.jwk
                    - private_key_file: p384.jwk
                    - private_key_file: junk.jwk
                    - kid: no-file
                    - private_key_file: a.jwk
                    - private_key_file: b.jwk
                """))
                .hasMessageContaining("a2a.card_signing_keys[0].private_key_file:")
                .hasMessageContaining("cannot be read")
                .hasMessageContaining("holds only a public key")
                .hasMessageContaining("is not an EC P-256 key")
                .hasMessageContaining("junk.jwk is not a JWK")
                .hasMessageContaining("a2a.card_signing_keys[4].private_key_file: required field is missing")
                .hasMessageContaining("2 keys are ACTIVE");
    }

    @Test
    void aRetiredKeyIsPublishedOnly() throws Exception {
        ECKey jwk = new ECKeyGenerator(Curve.P_256).generate();
        Files.writeString(dir.resolve("old.jwk"), jwk.toPublicJWK().toJSONString());
        GatewayYamlA2a a2a = parse("""
                a2a:
                  card_signing_keys:
                    - private_key_file: old.jwk
                      status: retired
                      retired_at: 2026-12-01T00:00:00Z
                """);
        GatewayYamlA2a.FileCardSigningKey key = a2a.cardSigningKeys().get(0);
        assertThat(key.key().status()).isEqualTo(A2aCardSigningKey.Status.RETIRED);
        assertThat(key.privateKey()).isNull();
        assertThatThrownBy(() -> parse("a2a:\n  card_signing_keys:\n    - private_key_file: old.jwk\n"
                + "      status: retired\n"))
                .hasMessageContaining("retired_at: required for a RETIRED key");
    }
}
