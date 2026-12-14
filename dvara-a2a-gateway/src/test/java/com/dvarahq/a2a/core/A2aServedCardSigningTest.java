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

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aCardTrustState;
import com.dvarahq.gateway.core.a2a.card.A2aCardSignatureVerifier;
import com.dvarahq.gateway.core.a2a.card.A2aCardSigner;
import com.dvarahq.gateway.core.a2a.card.A2aCardSigningKey;
import com.dvarahq.gateway.core.a2a.card.A2aCardSigningKeyRepository;
import com.dvarahq.core.util.JsonMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * The gateway signs the card it serves with the active key from the bundle, the same signature for the same
 * card (so its ETag is stable), serves it unsigned and audits once when it cannot use the key, and publishes its key set.
 */
class A2aServedCardSigningTest {

    private static final String PASSWORD = "gateway-master-password-for-tests";
    private static final String JKU = "https://gw.example/a2a/.well-known/jwks.json";
    private static final Instant NOW = Instant.parse("2026-10-10T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private static Map<String, Object> served(String version) {
        return A2aServedCard.rewrite(Map.of("name", "Researcher", "description", "d", "version", "1",
                        "skills", List.of(Map.of("id", "summarize", "name", "S", "description", "s", "tags", List.of())),
                        "x-dvara-signature-trust", "UNSIGNED"),
                "https://gw.example/a2a/researcher", A2aProtocolVersions.defaults().served(), version);
    }

    @Test
    void withNoKeyTheCardIsServedUnsigned_andTheKeySetIsEmpty() {
        A2aAuditWriter audit = mock(A2aAuditWriter.class);
        A2aServedCardSigning signing = new A2aServedCardSigning(A2aCardSigningKeyRepository.NONE, PASSWORD, audit, CLOCK);

        Map<String, Object> card = served("1.0");
        assertThat(signing.sign(card, "1.0", JKU)).isSameAs(card).doesNotContainKey("signatures");
        assertThat(signing.jwks()).isEqualTo(Map.of("keys", List.of()));
        verifyNoInteractions(audit);
    }

    @Test
    void theCardIsSignedInEachVersion_onceForTheSameCard() throws Exception {
        A2aCardSigningKey key = A2aCardSigner.generate(PASSWORD, "o", NOW);
        A2aServedCardSigning signing = new A2aServedCardSigning(() -> List.of(key), PASSWORD, null, CLOCK);
        A2aCardSignatureVerifier verifier = new A2aCardSignatureVerifier();
        String jwks = JsonMapper.instance().writeValueAsString(signing.jwks());

        for (String version : List.of("1.0", "0.3")) {
            Map<String, Object> first = signing.sign(served(version), version, JKU);
            Map<String, Object> again = signing.sign(served(version), version, JKU);
            assertThat(JsonMapper.instance().writeValueAsString(again))
                    .as("the same bytes, so the same ETag").isEqualTo(JsonMapper.instance().writeValueAsString(first));
            assertThat(verifier.verify(first, jwks).state()).as(version).isEqualTo(A2aCardTrustState.VERIFIED);
        }
        assertThat(jwks).doesNotContain("\"d\"").contains(key.kid());
    }

    /** A gateway whose master password cannot decrypt the key serves the card unsigned, never with a bad signature. */
    @Test
    void aKeyThisGatewayCannotDecryptLeavesTheCardUnsigned_andIsAuditedOnce() {
        A2aCardSigningKey key = A2aCardSigner.generate(PASSWORD, "o", NOW);
        A2aAuditWriter audit = mock(A2aAuditWriter.class);
        A2aServedCardSigning signing = new A2aServedCardSigning(() -> List.of(key), "a-different-password-here",
                audit, CLOCK);

        Map<String, Object> card = served("1.0");
        assertThat(signing.sign(card, "1.0", JKU)).isSameAs(card);
        assertThat(signing.sign(card, "1.0", JKU)).isSameAs(card);

        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, times(1)).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo("A2A_CARD_SIGNING_FAILED");
        assertThat(event.getValue().workspaceId()).isNull();
        assertThat(event.getValue().payload()).containsEntry("kid", key.kid());
        assertThat(String.valueOf(event.getValue().payload())).doesNotContain(key.encryptedPrivateKey());
    }

    /** A pod that has not yet received the rotated key signs with the old one, which the new key set still publishes. */
    @Test
    void aPodWithTheOldBundleSignsWithTheOldKey_andThePublishedSetStillChecksIt() throws Exception {
        A2aCardSigningKey old = A2aCardSigner.generate(PASSWORD, "o", NOW);
        A2aCardSigningKey next = A2aCardSigner.generate(PASSWORD, "o", NOW.plusSeconds(60));
        A2aCardSigningKey retired = new A2aCardSigningKey(old.kid(), old.algorithm(), old.publicJwk(), null,
                A2aCardSigningKey.Status.RETIRED, old.createdAt(), NOW.plusSeconds(60), "o");
        A2aServedCardSigning stalePod = new A2aServedCardSigning(() -> List.of(old), PASSWORD, null, CLOCK);
        A2aServedCardSigning newPod = new A2aServedCardSigning(() -> List.of(next, retired), PASSWORD, null, CLOCK);

        String jwks = JsonMapper.instance().writeValueAsString(newPod.jwks());
        A2aCardSignatureVerifier verifier = new A2aCardSignatureVerifier();
        assertThat(verifier.verify(stalePod.sign(served("1.0"), "1.0", JKU), jwks).state())
                .isEqualTo(A2aCardTrustState.VERIFIED);
        assertThat(verifier.verify(newPod.sign(served("1.0"), "1.0", JKU), jwks).state())
                .isEqualTo(A2aCardTrustState.VERIFIED);
    }
}
