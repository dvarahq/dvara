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

import com.dvarahq.core.model.ImageRequest;
import com.dvarahq.core.model.ImageResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AzureOpenAiProviderImagesTest {

    private MockRestServiceServer server;
    private AzureOpenAiProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://my-resource.openai.azure.com/openai");
        server = MockRestServiceServer.bindTo(builder).build();
        provider = new AzureOpenAiProvider(builder.build());
    }

    @Test
    void aDeploymentNamedAfterAnImageModelIsServed() {
        assertThat(provider.supportsImageGeneration("azure/gpt-image-1")).isTrue();
        assertThat(provider.supportsImageGeneration("azure/dall-e-3")).isTrue();
        assertThat(provider.supportsImageGeneration("azure/gpt-4o")).isFalse();
        assertThat(provider.supportsImageGeneration("gpt-image-1")).isFalse();
    }

    @Test
    void aGenerationGoesToTheDeploymentWithTheImagesApiVersionAndNoModelInTheBody() {
        server.expect(requestTo("https://my-resource.openai.azure.com/openai/deployments/gpt-image-1/images/generations"
                        + "?api-version=2025-04-01-preview"))
              .andExpect(method(HttpMethod.POST))
              .andExpect(jsonPath("$.model").doesNotExist())
              .andExpect(jsonPath("$.prompt").value("a lighthouse"))
              .andRespond(withSuccess("""
                      {"created": 2, "data": [{"b64_json": "aGk="}],
                       "usage": {"input_tokens": 10, "output_tokens": 272, "total_tokens": 282}}
                      """, MediaType.APPLICATION_JSON));

        ImageResponse resp = provider.generateImages(ImageRequest.builder()
                .model("azure/gpt-image-1").prompt("a lighthouse").build());

        server.verify();
        assertThat(resp.getData()).hasSize(1);
        assertThat(resp.getUsage().totalTokens()).isEqualTo(282);
    }

    @Test
    void anEditGoesToAGptImageDeployment_andAzureServesNoVariations() {
        assertThat(provider.supportsImageEdit("azure/gpt-image-1")).isTrue();
        assertThat(provider.supportsImageEdit("azure/dall-e-3")).isFalse();
        assertThat(provider.supportsImageVariation("azure/dall-e-2")).isFalse();

        server.expect(requestTo("https://my-resource.openai.azure.com/openai/deployments/gpt-image-1/images/edits"
                        + "?api-version=2025-04-01-preview"))
              .andExpect(content().string(not(containsString("name=\"model\""))))
              .andRespond(withSuccess("""
                      {"created": 5, "data": [{"b64_json": "aGk="}]}
                      """, MediaType.APPLICATION_JSON));

        provider.editImages(ImageRequest.builder().model("azure/gpt-image-1").prompt("brighter")
                .images(java.util.List.of(new ImageRequest.ImageFile(new byte[] {1}, "a.png", "image/png")))
                .build());
        server.verify();
    }
}
