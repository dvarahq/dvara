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
import com.dvarahq.gateway.core.a2a.A2aSecuritySchemes;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Produces the HTTP auth headers DVARA sends to a peer agent, dispatching on the agent's
 * {@link A2aAuthScheme} and {@link A2aAuthMode}.
 *
 * <ul>
 *   <li><b>DELEGATED</b> (any scheme) — a token that acts for the caller, as {@code Authorization: Bearer}: the
 *       caller's token exchanged at the peer's token endpoint (RFC 8693), or, when the operator chose it
 *       explicitly, the caller's own token passed through unchanged. The peer enforces that end user's
 *       permissions.</li>
 *   <li><b>STORED · API_KEY</b> — the resolved secret in the {@code X-API-Key} header.</li>
 *   <li><b>STORED · HTTP / OAUTH2 / OPENID_CONNECT</b> — the resolved secret as
 *       {@code Authorization: Bearer}. The credential is a stored, pre-obtained token, or
 *       a token the gateway obtained with client credentials ({@link A2aUpstreamOAuth});
 *       the authorization code and device flows are not run. Which flow the token came from is
 *       recorded on the row ({@code oauth_flow}, {@code oauth_pkce}) and checked by
 *       {@link #refusal} before the hop.</li>
 *   <li><b>STORED · AWS_SIGV4</b> — no header here; every request is signed with SigV4 once its body is
 *       written ({@link A2aUpstreamSigV4}).</li>
 *   <li><b>STORED · MUTUAL_TLS</b> — no header; the client certificate is presented at the TLS
 *       layer. Per-agent client-cert provisioning via the TLS customizer is a v1 follow-up, so
 *       v1 uses the connector's default TLS context.</li>
 * </ul>
 *
 * <p>When no credential is resolved (public peer), no auth headers are added (fail-soft).</p>
 */
public final class A2aAuthSchemeInjector {

    public static final String API_KEY_HEADER = "X-API-Key";
    public static final String AUTHORIZATION = "Authorization";

    private A2aAuthSchemeInjector() {
    }

    /** The error code of an outbound hop refused for its auth configuration. */
    public static final String AUTH_CONFIG_INVALID = "A2A_AUTH_CONFIG_INVALID";

    /**
     * Why this agent must not be called, or null. A deprecated OAuth flow (Implicit, Password) on the
     * row, or a peer card requiring PKCE that the stored Authorization Code credential cannot satisfy, refuses
     * the hop before any credential leaves the gateway: a hop without the proof the peer asked for must fail,
     * not proceed quietly.
     */
    public static String refusal(A2aAgent agent) {
        return A2aSecuritySchemes.rejectOutbound(agent);
    }

    public static Map<String, String> authHeaders(A2aAgent agent, A2aRequest request) {
        Map<String, String> headers = new LinkedHashMap<>();
        String credential = request.getResolvedCredential();
        if (credential == null || credential.isBlank()) {
            return headers;
        }

        // DELEGATED (OBO): the exchanged token, or the caller's own by explicit choice, as Bearer whatever the
        // peer's declared scheme.
        if (agent.getAuthMode() == A2aAuthMode.DELEGATED) {
            headers.put(AUTHORIZATION, "Bearer " + credential);
            return headers;
        }

        A2aAuthScheme scheme = agent.getAuthScheme() != null ? agent.getAuthScheme() : A2aAuthScheme.API_KEY;
        switch (scheme) {
            case API_KEY -> headers.put(API_KEY_HEADER, credential);
            case HTTP, OAUTH2, OPENID_CONNECT -> headers.put(AUTHORIZATION, "Bearer " + credential);
            case MUTUAL_TLS -> { /* no header — client cert presented at the TLS layer (v1 follow-up) */ }
            case AWS_SIGV4 -> { /* No header here — the request is signed last (UpstreamSigV4Interceptor) */ }
        }
        return headers;
    }
}
