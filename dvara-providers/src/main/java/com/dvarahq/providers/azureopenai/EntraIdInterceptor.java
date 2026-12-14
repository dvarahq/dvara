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
package com.dvarahq.providers.azureopenai;

import com.dvarahq.providers.support.CredentialInterceptor;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

import java.io.IOException;
import java.util.Locale;

/**
 * Signs each Azure OpenAI request with an Entra ID access token, {@code Authorization: Bearer}, in place of the
 * {@code api-key} header. The token comes from {@link EntraIdTokens}, which keeps it until shortly before it expires,
 * so a request fetches nothing while the token is fresh.
 */
public class EntraIdInterceptor implements ClientHttpRequestInterceptor {

    private final EntraIdTokens tokens;
    private final String fingerprintName;

    public EntraIdInterceptor(EntraIdTokens tokens) {
        this.tokens = tokens;
        EntraIdTokens.Settings s = tokens.settings();
        String who = s.clientId() == null || s.clientId().isBlank() ? "system-assigned" : s.clientId();
        // The fingerprint names the identity, not the short-lived token, so calls made as one identity group together.
        this.fingerprintName = "entra:" + s.mode().name().toLowerCase(Locale.ROOT) + ":" + who;
    }

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        String token = tokens.token().value();
        request.getHeaders().remove("api-key");
        request.getHeaders().setBearerAuth(token);
        CredentialInterceptor.recordFingerprint(fingerprintName);
        return execution.execute(request, body);
    }
}
