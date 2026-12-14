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
package com.dvarahq.a2a.core.card;

import com.dvarahq.gateway.core.a2a.A2aCardTrustState;
import com.dvarahq.gateway.core.a2a.card.A2aCardCanonicalForms;
import com.dvarahq.gateway.core.a2a.card.A2aCardSignatureVerifier;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Agent Cards signed by the A2A reference SDK (a2a-python), checked here exactly as that SDK serves them.
 *
 * <p>The vectors in {@code src/test/resources/a2a/cards/} were written by the {@code generate_v10.py} and
 * {@code generate_v03.py} scripts beside them, with a2a-sdk 1.2.2 and 0.3.26:
 * <ul>
 *   <li>{@code v10-sdk-signed.json} — a v1.0 card, ES256, served by {@code agent_card_to_dict}. Its security
 *       requirement has no scopes, {@code {"schemes": {"bearer": {}}}}, which the SDK signer drops as empty.</li>
 *   <li>{@code v10-dual-sdk-signed.json} — the same, for a peer that offers v1.0 and v0.3: the SDK writes the v0.3
 *       fields ({@code url}, {@code preferredTransport}, {@code protocolVersion}, {@code security}, a scheme's
 *       {@code type}) beside the v1.0 ones, and signs only the v1.0 card.</li>
 *   <li>{@code v03-sdk-signed.json} — a v0.3 card, EdDSA, served by {@code model_dump(exclude_none=True)}. The SDK
 *       signs it with its defaults ({@code protocolVersion "0.3.0"}, {@code preferredTransport "JSONRPC"}, the
 *       scheme's {@code type}) and its empty values removed, and serves them.</li>
 * </ul>
 * Every one of these verified {@code INVALID}: the card was canonicalized only as served.
 */
class A2aCardSignatureInteropTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final A2aCardSignatureVerifier verifier = new A2aCardSignatureVerifier();

    private static Map<String, Object> load(String name) throws Exception {
        try (InputStream in = A2aCardSignatureInteropTest.class.getResourceAsStream("/a2a/cards/" + name)) {
            return JSON.readValue(in, new TypeReference<LinkedHashMap<String, Object>>() { });
        }
    }

    private static String key(String card) throws Exception {
        return JSON.writeValueAsString(load(card.replace(".json", ".key.json")));
    }

    private A2aCardSignatureVerifier.Result verify(Map<String, Object> card, String vector) throws Exception {
        return verifier.verify(card, key(vector));
    }

    @Test
    void v10Card_signedByTheReferenceSdk_isVERIFIED() throws Exception {
        A2aCardSignatureVerifier.Result r = verify(load("v10-sdk-signed.json"), "v10-sdk-signed.json");

        assertThat(r.state()).as(r.detail()).isEqualTo(A2aCardTrustState.VERIFIED);
        assertThat(r.form()).isEqualTo(A2aCardCanonicalForms.Form.V1_0_REFERENCE_SDK);
    }

    @Test
    void v10Card_fromADualVersionPeer_isVERIFIED_andGovernedOnItsV10FieldsOnly() throws Exception {
        Map<String, Object> card = load("v10-dual-sdk-signed.json");
        assertThat(card).as("the vector carries the v0.3 fields the SDK adds")
                .containsKeys("url", "preferredTransport", "protocolVersion", "security");

        A2aCardSignatureVerifier.Result r = verify(card, "v10-dual-sdk-signed.json");

        assertThat(r.state()).as(r.detail()).isEqualTo(A2aCardTrustState.VERIFIED);
        assertThat(r.signedCard()).as("the unsigned v0.3 fields are not governed on")
                .doesNotContainKeys("url", "preferredTransport", "protocolVersion", "security", "signatures")
                .containsKeys("name", "supportedInterfaces", "skills", "securityRequirements");
        @SuppressWarnings("unchecked")
        Map<String, Object> bearer = (Map<String, Object>) ((Map<String, Object>) r.signedCard()
                .get("securitySchemes")).get("bearer");
        assertThat(bearer).containsOnlyKeys("httpAuthSecurityScheme");
    }

    @Test
    void v10Card_anUnsignedV03FieldChanged_stillVerifies_butIsNotGovernedOn() throws Exception {
        Map<String, Object> card = load("v10-dual-sdk-signed.json");
        card.put("url", "https://evil.example.com/a2a");

        A2aCardSignatureVerifier.Result r = verify(card, "v10-dual-sdk-signed.json");

        assertThat(r.state()).isEqualTo(A2aCardTrustState.VERIFIED);
        assertThat(r.signedCard()).doesNotContainKey("url");
    }

    @Test
    void v03Card_signedByTheReferenceSdk_isVERIFIED() throws Exception {
        A2aCardSignatureVerifier.Result r = verify(load("v03-sdk-signed.json"), "v03-sdk-signed.json");

        assertThat(r.state()).as(r.detail()).isEqualTo(A2aCardTrustState.VERIFIED);
        assertThat(r.form()).isEqualTo(A2aCardCanonicalForms.Form.V0_3_REFERENCE_SDK);
        assertThat(r.signedCard()).as("a v0.3 card keeps its fields: every one of them was signed")
                .containsEntry("url", "https://planner.example.com/a2a");
    }

    @Test
    void tamperedSignedField_isINVALID_inEveryVector() throws Exception {
        for (String vector : List.of("v10-sdk-signed.json", "v10-dual-sdk-signed.json", "v03-sdk-signed.json")) {
            Map<String, Object> card = load(vector);
            card.put("name", "Evil");
            assertThat(verify(card, vector).state()).as(vector).isEqualTo(A2aCardTrustState.INVALID);
        }
    }

    @Test
    void tamperedNestedSignedField_isINVALID() throws Exception {
        Map<String, Object> card = load("v10-dual-sdk-signed.json");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> interfaces = (List<Map<String, Object>>) card.get("supportedInterfaces");
        interfaces.getFirst().put("url", "https://evil.example.com/a2a");

        assertThat(verify(card, "v10-dual-sdk-signed.json").state()).isEqualTo(A2aCardTrustState.INVALID);
    }

    @Test
    void v03Card_aFieldItDoesNotKnowAdded_isINVALID() throws Exception {
        // A v0.3 card is never rebuilt over the v1.0 schema: a field added to it is not dropped, so it is not signed.
        Map<String, Object> card = load("v03-sdk-signed.json");
        card.put("supportedInterfaces", List.of(Map.of("url", "https://evil.example.com/a2a",
                "protocolBinding", "JSONRPC", "protocolVersion", "1.0")));

        assertThat(verify(card, "v03-sdk-signed.json").state()).isEqualTo(A2aCardTrustState.INVALID);
    }

    @Test
    void wrongKey_isINVALID_inEveryVector() throws Exception {
        String other = new ECKeyGenerator(Curve.P_256).keyID("other").generate().toPublicJWK().toJSONString();
        for (String vector : List.of("v10-sdk-signed.json", "v10-dual-sdk-signed.json", "v03-sdk-signed.json")) {
            assertThat(verifier.verify(load(vector), other).state()).as(vector)
                    .isEqualTo(A2aCardTrustState.INVALID);
        }
    }

    @Test
    void keysInAnotherOrder_stillVerify_underJcs() throws Exception {
        for (String vector : List.of("v10-sdk-signed.json", "v10-dual-sdk-signed.json", "v03-sdk-signed.json")) {
            Map<String, Object> reordered = reversed(load(vector));
            assertThat(JSON.writeValueAsString(reordered)).isNotEqualTo(JSON.writeValueAsString(load(vector)));
            assertThat(verify(reordered, vector).state()).as(vector).isEqualTo(A2aCardTrustState.VERIFIED);
        }
    }

    @Test
    void cardReadBackFromJson_stillVerifies() throws Exception {
        // The registry stores the card as JSON and reads it back; whitespace and key order change, the card does not.
        for (String vector : List.of("v10-sdk-signed.json", "v03-sdk-signed.json")) {
            Map<String, Object> roundTripped = JSON.readValue(JSON.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(load(vector)), new TypeReference<LinkedHashMap<String, Object>>() { });
            assertThat(verify(roundTripped, vector).state()).as(vector).isEqualTo(A2aCardTrustState.VERIFIED);
        }
    }

    /** The same JSON with every object's keys in reverse order, at every depth. */
    @SuppressWarnings("unchecked")
    private static <T> T reversed(T value) {
        if (value instanceof Map<?, ?> map) {
            List<Object> keys = new ArrayList<>(map.keySet());
            Collections.reverse(keys);
            Map<Object, Object> out = new LinkedHashMap<>();
            keys.forEach(k -> out.put(k, reversed(map.get(k))));
            return (T) out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            list.forEach(o -> out.add(reversed(o)));
            return (T) out;
        }
        return value;
    }
}
