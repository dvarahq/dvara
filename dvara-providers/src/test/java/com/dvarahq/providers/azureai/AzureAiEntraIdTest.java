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
package com.dvarahq.providers.azureai;

import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.EmbeddingRequest;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.providers.azureopenai.EntraIdTokens;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Azure AI Foundry signs chat and embeddings calls with an Entra ID Bearer token in Entra ID mode, and sends no key. */
class AzureAiEntraIdTest {

    static final String BASE = "https://my-resource.services.ai.azure.com/models";
    static final String IMDS = "http://imds.test/metadata/identity/oauth2/token";
    static final String ANSWER = """
            {"id":"c1","object":"chat.completion","created":1,"model":"Phi-4",
             "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
            """;

    @Test
    void entraIdModeSendsABearerTokenAndNoApiKey_fetchingTheTokenOnceForChatAndEmbeddings() {
        RestClient.Builder tokenClient = RestClient.builder();
        MockRestServiceServer imds = MockRestServiceServer.bindTo(tokenClient).build();
        imds.expect(requestTo(containsString(IMDS)))
                .andRespond(withSuccess("{\"access_token\":\"entra-token\",\"expires_in\":3600}",
                        MediaType.APPLICATION_JSON));
        EntraIdTokens tokens = new EntraIdTokens(tokenClient.build(), new EntraIdTokens.Settings(
                EntraIdTokens.Mode.MANAGED_IDENTITY, null, null, null, null, null, null, IMDS), () -> null);

        RestClient.Builder upstream = RestClient.builder();
        MockRestServiceServer foundry = MockRestServiceServer.bindTo(upstream).build();
        foundry.expect(requestTo(containsString("/models/chat/completions?api-version=")))
                .andExpect(header("Authorization", "Bearer entra-token"))
                .andExpect(headerDoesNotExist("api-key"))
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));
        foundry.expect(requestTo(containsString("/models/embeddings?api-version=")))
                .andExpect(header("Authorization", "Bearer entra-token"))
                .andExpect(headerDoesNotExist("api-key"))
                .andRespond(withSuccess("{\"data\":[{\"index\":0,\"embedding\":[0.5]}],\"usage\":{\"prompt_tokens\":1,\"total_tokens\":1}}",
                        MediaType.APPLICATION_JSON));
        AzureAiProvider provider = new AzureAiProvider(tokens, BASE, null, upstream);

        provider.chat(ChatRequest.builder().model("azure-ai/Phi-4")
                .messages(List.of(MultimodalMessage.user("hi"))).build());
        provider.embed(EmbeddingRequest.builder().model("azure-ai/embed-v-4-0").input("hi").build());

        foundry.verify();
        imds.verify();
    }
}
