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

import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.secret.SecretProvider;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Optional;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Azure OpenAI signs each call with an Entra ID Bearer token in Entra ID mode, and with its api-key otherwise. */
class AzureOpenAiEntraIdTest {

    static final String BASE = "https://my-resource.openai.azure.com/openai";
    static final String IMDS = "http://imds.test/metadata/identity/oauth2/token";
    static final String ANSWER = """
            {"id":"c1","object":"chat.completion","created":1,"model":"gpt-4o",
             "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
            """;

    @Test
    void entraIdModeSendsABearerTokenAndNoApiKey_fetchingTheTokenOnceForSeveralCalls() {
        RestClient.Builder tokenClient = RestClient.builder();
        MockRestServiceServer imds = MockRestServiceServer.bindTo(tokenClient).build();
        imds.expect(requestTo(containsString(IMDS)))
                .andRespond(withSuccess("{\"access_token\":\"entra-token\",\"expires_in\":3600}",
                        MediaType.APPLICATION_JSON));
        EntraIdTokens tokens = new EntraIdTokens(tokenClient.build(), new EntraIdTokens.Settings(
                EntraIdTokens.Mode.MANAGED_IDENTITY, null, null, null, null, null, null, IMDS), () -> null);

        RestClient.Builder upstream = RestClient.builder();
        MockRestServiceServer azure = MockRestServiceServer.bindTo(upstream).build();
        for (int i = 0; i < 2; i++) {
            azure.expect(requestTo(containsString("/deployments/gpt-4o/chat/completions")))
                    .andExpect(header("Authorization", "Bearer entra-token"))
                    .andExpect(headerDoesNotExist("api-key"))
                    .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));
        }
        AzureOpenAiProvider provider = new AzureOpenAiProvider(tokens, BASE, upstream);

        provider.chat(request());
        provider.chat(request());

        azure.verify();
        imds.verify();
    }

    @Test
    void apiKeyModeIsUnchanged_theKeyGoesInTheApiKeyHeaderAndNoBearer() {
        SecretProvider secrets = key -> "provider.azure-openai.api-key".equals(key)
                ? Optional.of("the-key") : Optional.empty();
        RestClient.Builder upstream = RestClient.builder();
        MockRestServiceServer azure = MockRestServiceServer.bindTo(upstream).build();
        azure.expect(requestTo(containsString("/deployments/gpt-4o/chat/completions")))
                .andExpect(header("api-key", "the-key"))
                .andExpect(headerDoesNotExist("Authorization"))
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        new AzureOpenAiProvider(secrets, BASE, upstream).chat(request());

        azure.verify();
    }

    private static ChatRequest request() {
        return ChatRequest.builder()
                .model("azure/gpt-4o")
                .messages(List.of(MultimodalMessage.user("hi")))
                .build();
    }
}
