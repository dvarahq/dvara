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

import com.dvarahq.core.model.VideoRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AzureOpenAiProviderVideosTest {

    private MockRestServiceServer server;
    private AzureOpenAiProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://my-resource.openai.azure.com/openai");
        server = MockRestServiceServer.bindTo(builder).build();
        provider = new AzureOpenAiProvider(builder.build());
    }

    @Test
    void aDeploymentNamedAfterASoraModelIsServed() {
        assertThat(provider.supportsVideoGeneration("azure/sora-2")).isTrue();
        assertThat(provider.supportsVideoGeneration("azure/gpt-4o")).isFalse();
        assertThat(provider.supportsVideoGeneration("sora-2")).isFalse();
    }

    @Test
    void aJobGoesToTheV1ApiWithTheDeploymentAsTheModel() {
        server.expect(requestTo("https://my-resource.openai.azure.com/openai/v1/videos"))
              .andExpect(method(HttpMethod.POST))
              .andExpect(content().string(org.hamcrest.Matchers.containsString("sora-2")))
              .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("azure/"))))
              .andRespond(withSuccess("{\"id\": \"task_1\", \"status\": \"queued\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://my-resource.openai.azure.com/openai/v1/videos/task_1"))
              .andExpect(method(HttpMethod.GET))
              .andRespond(withSuccess("{\"id\": \"task_1\", \"status\": \"completed\", \"seconds\": \"4\"}",
                      MediaType.APPLICATION_JSON));

        assertThat(provider.createVideo(VideoRequest.builder().model("azure/sora-2").prompt("waves").build()).getId())
                .isEqualTo("task_1");
        assertThat(provider.getVideo("azure/sora-2", "task_1").isCompleted()).isTrue();
        server.verify();
    }
}
