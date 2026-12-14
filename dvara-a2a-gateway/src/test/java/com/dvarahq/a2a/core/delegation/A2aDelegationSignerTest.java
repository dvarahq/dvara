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
package com.dvarahq.a2a.core.delegation;

import com.dvarahq.gateway.core.a2a.A2aDelegationChain;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The delegation token's signature, and which key signs it. */
class A2aDelegationSignerTest {

    private static final String AUDIT_SECRET = "audit-secret-shared-by-every-pod-0123456789";

    private static A2aDelegationChain chain() {
        return new A2aDelegationChain(2, "acme-travel", "trip-42", List.of(A2aDelegationChain.Hop.of("planner", "plan"), A2aDelegationChain.Hop.of("budget", "price")),
                1_790_000_000L, 1_790_000_900L);
    }

    @Test
    void aSignedChainVerifiesToTheSameChain() {
        A2aDelegationSigner signer = A2aDelegationSigner.fromSecrets("delegation-key-for-tests-0123456789abcdef", AUDIT_SECRET);
        A2aDelegationSigner.Verification v = signer.verify(signer.sign(chain()));

        assertThat(v.ok()).isTrue();
        assertThat(v.chain()).isEqualTo(chain());
        assertThat(v.chain().depth()).isEqualTo(2);
        assertThat(v.chain().lastAgent()).isEqualTo("budget");
    }

    /** The example in the issue: a chain edited to [] no longer verifies. */
    @Test
    void aChangedChainDoesNotVerify() {
        A2aDelegationSigner signer = A2aDelegationSigner.fromSecrets("delegation-key-for-tests-0123456789abcdef", null);
        String token = signer.sign(chain());
        String tag = token.substring(token.indexOf('.'));
        String edited = Base64.getUrlEncoder().withoutPadding().encodeToString(
                "{\"v\":1,\"ws\":\"acme-travel\",\"sid\":\"trip-42\",\"chain\":[],\"iat\":1790000000,\"exp\":1790000900}"
                        .getBytes(StandardCharsets.UTF_8));

        assertThat(signer.verify(edited + tag).reason()).isEqualTo("signature");
    }

    @Test
    void aChainSignedWithAnotherKeyDoesNotVerify() {
        String token = A2aDelegationSigner.fromSecrets("key-of-pod-1-0123456789abcdef-0123456789", null).sign(chain());

        assertThat(A2aDelegationSigner.fromSecrets("key-of-another-install-0123456789abcdef", null).verify(token).reason())
                .isEqualTo("signature");
    }

    @Test
    void twoPodsWithTheSameConfiguredKeyAcceptEachOthersChains() {
        A2aDelegationSigner pod1 = A2aDelegationSigner.fromSecrets("shared-delegation-key-0123456789abcdef", AUDIT_SECRET);
        A2aDelegationSigner pod2 = A2aDelegationSigner.fromSecrets("shared-delegation-key-0123456789abcdef", AUDIT_SECRET);

        assertThat(pod2.verify(pod1.sign(chain())).ok()).isTrue();
        assertThat(pod1.verify(pod2.sign(chain())).ok()).isTrue();
    }

    @Test
    void withOnlyTheAuditSecretTheDerivedKeyIsUsedAndTwoPodsAgree() {
        A2aDelegationSigner pod1 = A2aDelegationSigner.fromSecrets("", AUDIT_SECRET);
        A2aDelegationSigner pod2 = A2aDelegationSigner.fromSecrets(null, AUDIT_SECRET);

        assertThat(pod1.keySource()).isEqualTo(A2aDelegationSigner.KeySource.DERIVED_FROM_AUDIT_SECRET);
        assertThat(pod2.verify(pod1.sign(chain())).ok()).isTrue();
        // Derived, not the audit secret itself: a token signed with the raw audit secret does not verify.
        assertThat(pod1.verify(A2aDelegationSigner.fromSecrets(AUDIT_SECRET, null).sign(chain())).ok()).isFalse();
    }

    /** Setting the property rotates the key: chains signed with the derived key are refused. */
    @Test
    void settingTheSigningSecretRotatesTheKey() {
        String derivedToken = A2aDelegationSigner.fromSecrets(null, AUDIT_SECRET).sign(chain());
        A2aDelegationSigner rotated = A2aDelegationSigner.fromSecrets("new-delegation-key-0123456789abcdef-012", AUDIT_SECRET);

        assertThat(rotated.keySource()).isEqualTo(A2aDelegationSigner.KeySource.CONFIGURED);
        assertThat(rotated.verify(derivedToken).reason()).isEqualTo("signature");
    }

    @Test
    void withNoSecretAtAllNothingCanBeSignedOrVerified() {
        A2aDelegationSigner none = A2aDelegationSigner.fromSecrets(" ", null);

        assertThat(none.available()).isFalse();
        assertThat(none.keySource()).isEqualTo(A2aDelegationSigner.KeySource.NONE);
        assertThat(none.verify("abc.def").ok()).isFalse();
    }

    @Test
    void malformedTokensAreRefusedNotThrown() {
        A2aDelegationSigner signer = A2aDelegationSigner.fromSecrets("delegation-key-for-tests-0123456789abcdef", null);
        for (String token : new String[]{"", "no-dot", ".tag", "payload.", "a.b.c", "payload.!!!",
                "x".repeat(A2aDelegationSigner.MAX_TOKEN_LENGTH + 1)}) {
            assertThat(signer.verify(token).ok()).as(token.length() > 40 ? "overlong" : token).isFalse();
        }
    }

    @Test
    void theChainsTextNamesOnlyTheDepthAndTheAgents() {
        assertThat(chain().toString()).isEqualTo("A2aDelegationChain[depth=2, agents=[planner, budget]]");
    }
}
