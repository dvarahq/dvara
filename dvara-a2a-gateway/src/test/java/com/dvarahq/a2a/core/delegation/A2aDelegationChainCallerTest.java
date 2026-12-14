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
import com.dvarahq.gateway.core.a2a.A2aRequest;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The chain the gateway signs records the person a run is for: their verified subject, issuer and
 * groups, never a token. A chain with no caller is signed exactly as before.
 */
class A2aDelegationChainCallerTest {

    private static final String KEY = "delegation-key-for-tests-0123456789abcdef";
    private static final A2aDelegationSigner SIGNER = A2aDelegationSigner.fromSecrets(KEY, null);

    private static A2aDelegationChain chain(A2aDelegationChain.Caller caller) {
        return A2aDelegationChain.root("acme", "s1", A2aDelegationChain.Hop.of("planner", "plan"), 1_790_000_000L,
                900L, caller).append(A2aDelegationChain.Hop.of("budget", "price"));
    }

    private static String payload(String token) {
        return new String(Base64.getUrlDecoder().decode(token.substring(0, token.indexOf('.'))),
                StandardCharsets.UTF_8);
    }

    @Test
    void theCallerAndGroupsRoundTripAndSurviveAppend() {
        A2aDelegationChain.Caller caller = A2aDelegationChain.Caller.of("u-42", "https://idp.example",
                List.of("finance", "travel"));

        A2aDelegationSigner.Verification v = SIGNER.verify(SIGNER.sign(chain(caller)));

        assertThat(v.ok()).isTrue();
        assertThat(v.chain().caller()).isEqualTo(caller);
        assertThat(v.chain().append(A2aDelegationChain.Hop.of("hotel", "book")).caller()).isEqualTo(caller);
    }

    @Test
    void aChainWithNoCallerIsSignedAsBefore() {
        String token = SIGNER.sign(chain(null));

        assertThat(payload(token)).doesNotContain("caller");
        assertThat(SIGNER.verify(token).chain().caller()).isNull();
    }

    @Test
    void theTokenCarriesIdentityAndGroupsOnly() {
        String body = payload(SIGNER.sign(chain(A2aDelegationChain.Caller.of("u-42", "https://idp.example",
                List.of("finance")))));

        assertThat(body).contains("\"caller\":{\"sub\":\"u-42\",\"iss\":\"https://idp.example\",\"groups\":[\"finance\"]}");
    }

    @Test
    void aSignedButMalformedCallerIsRefused() {
        // The same key signs a body whose caller has no subject: refused, never read as "no caller".
        String forged = signedBody("{\"v\":2,\"ws\":\"acme\",\"sid\":\"s1\",\"chain\":[{\"a\":\"planner\",\"s\":\"plan\"}],"
                + "\"iat\":1790000000,\"exp\":1790000900,\"caller\":{\"groups\":[\"admins\"]}}");

        assertThat(SIGNER.verify(forged).ok()).isFalse();
        assertThat(SIGNER.verify(forged).reason()).isEqualTo("malformed");
    }

    @Test
    void onlyAVerifiedPersonWithAnIssuerIsRecorded() {
        A2aRequest person = A2aRequest.builder().authSubject("u-42").authIssuer("https://idp.example")
                .authGroups(List.of("finance")).build();
        A2aRequest agentActingAsItself = A2aRequest.builder().authSubject("actor-7").build();

        assertThat(A2aDelegation.caller(person)).isEqualTo(
                A2aDelegationChain.Caller.of("u-42", "https://idp.example", List.of("finance")));
        assertThat(A2aDelegation.caller(agentActingAsItself)).isNull();
        assertThat(A2aDelegation.caller(A2aRequest.builder().build())).isNull();
    }

    /** A body tagged with the test key, as the gateway tags one. */
    private static String signedBody(String json) {
        String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(KEY.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return payload + "." + Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.US_ASCII)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
