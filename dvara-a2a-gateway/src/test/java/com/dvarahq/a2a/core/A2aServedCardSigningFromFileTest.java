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
package com.dvarahq.a2a.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.dvarahq.a2a.core.file.FileA2aCardSigningKeyRepository;
import com.dvarahq.a2a.core.file.GatewayYamlA2a;
import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.gateway.core.a2a.A2aCardTrustState;
import com.dvarahq.gateway.core.a2a.card.A2aCardSignatureVerifier;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A gateway that runs alone signs the Agent Card it serves with a key read from the file gateway.yaml names,
 * held in memory, with no master password; the card verifies against the gateway's key set.
 */
class A2aServedCardSigningFromFileTest {

    private static final String JKU = "https://gw.example/a2a/.well-known/jwks.json";

    @TempDir
    Path dir;

    private static Map<String, Object> served(String version) {
        return A2aServedCard.rewrite(Map.of("name", "Researcher", "description", "d", "version", "1",
                        "skills", List.of(Map.of("id", "summarize", "name", "S", "description", "s", "tags", List.of())),
                        "x-dvara-signature-trust", "UNSIGNED"),
                "https://gw.example/a2a/researcher", A2aProtocolVersions.defaults().served(), version);
    }

    @Test
    void aKeyFromAFileSignsTheCard_withNoMasterPassword() throws Exception {
        ECKey jwk = new ECKeyGenerator(Curve.P_256).generate();
        Files.writeString(dir.resolve("card.jwk"), jwk.toJSONString());
        GatewayYamlA2a a2a = GatewayYamlA2a.parse(
                "a2a:\n  card_signing_keys:\n    - private_key_file: card.jwk\n      kid: card-1\n", "gateway.yaml", dir);
        FileA2aCardSigningKeyRepository keys = new FileA2aCardSigningKeyRepository(a2a.cardSigningKeys());

        A2aServedCardSigning signing = new A2aServedCardSigning(keys, null, null, null);
        signing.setClearKeys(keys);
        String jwks = JsonMapper.instance().writeValueAsString(signing.jwks());
        A2aCardSignatureVerifier verifier = new A2aCardSignatureVerifier();

        for (String version : List.of("1.0", "0.3")) {
            Map<String, Object> signed = signing.sign(served(version), version, JKU);
            assertThat(signed).containsKey("signatures");
            assertThat(verifier.verify(signed, jwks).state()).as(version).isEqualTo(A2aCardTrustState.VERIFIED);
        }
        assertThat(jwks).contains("card-1").doesNotContain("\"d\"");
        assertThat(keys.toString()).doesNotContain(jwk.getD().toString());
    }

    @Test
    void withoutTheClearKeyTheCardIsServedUnsigned() throws Exception {
        Files.writeString(dir.resolve("card.jwk"), new ECKeyGenerator(Curve.P_256).generate().toJSONString());
        GatewayYamlA2a a2a = GatewayYamlA2a.parse(
                "a2a:\n  card_signing_keys:\n    - private_key_file: card.jwk\n", "gateway.yaml", dir);
        FileA2aCardSigningKeyRepository keys = new FileA2aCardSigningKeyRepository(a2a.cardSigningKeys());

        A2aServedCardSigning signing = new A2aServedCardSigning(keys, null, null, null);
        Map<String, Object> card = served("1.0");
        assertThat(signing.sign(card, "1.0", JKU)).isSameAs(card);
    }
}
