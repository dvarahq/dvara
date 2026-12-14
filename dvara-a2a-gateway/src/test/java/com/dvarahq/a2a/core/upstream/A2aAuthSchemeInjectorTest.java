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
package com.dvarahq.a2a.core.upstream;

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aAuthScheme;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class A2aAuthSchemeInjectorTest {

    private static A2aRequest reqWithCredential(String cred) {
        return A2aRequest.builder().resolvedCredential(cred).build();
    }

    private static A2aAgent agent(A2aAuthScheme scheme, A2aAuthMode mode) {
        return A2aAgent.builder().authScheme(scheme).authMode(mode).build();
    }

    @Test
    void apiKey_stored_usesXApiKeyHeader() {
        Map<String, String> h = A2aAuthSchemeInjector.authHeaders(
                agent(A2aAuthScheme.API_KEY, A2aAuthMode.STORED), reqWithCredential("secret-key"));
        assertThat(h).containsEntry("X-API-Key", "secret-key").doesNotContainKey("Authorization");
    }

    @Test
    void httpOauth2Oidc_stored_useBearer() {
        for (A2aAuthScheme scheme : new A2aAuthScheme[]{
                A2aAuthScheme.HTTP, A2aAuthScheme.OAUTH2, A2aAuthScheme.OPENID_CONNECT}) {
            Map<String, String> h = A2aAuthSchemeInjector.authHeaders(
                    agent(scheme, A2aAuthMode.STORED), reqWithCredential("tok-" + scheme));
            assertThat(h).as(scheme.name()).containsEntry("Authorization", "Bearer tok-" + scheme);
        }
    }

    @Test
    void mutualTls_stored_addsNoHeader() {
        Map<String, String> h = A2aAuthSchemeInjector.authHeaders(
                agent(A2aAuthScheme.MUTUAL_TLS, A2aAuthMode.STORED), reqWithCredential("cert-ref"));
        assertThat(h).isEmpty();
    }

    @Test
    void delegated_anyScheme_forwardsCallerTokenAsBearer() {
        // DELEGATED overrides the declared scheme — the caller's OBO token is a bearer passthrough.
        Map<String, String> h = A2aAuthSchemeInjector.authHeaders(
                agent(A2aAuthScheme.API_KEY, A2aAuthMode.DELEGATED), reqWithCredential("obo-token"));
        assertThat(h).containsEntry("Authorization", "Bearer obo-token");
    }

    @Test
    void noCredential_addsNoHeaders() {
        assertThat(A2aAuthSchemeInjector.authHeaders(
                agent(A2aAuthScheme.API_KEY, A2aAuthMode.STORED), reqWithCredential(null))).isEmpty();
    }
}
