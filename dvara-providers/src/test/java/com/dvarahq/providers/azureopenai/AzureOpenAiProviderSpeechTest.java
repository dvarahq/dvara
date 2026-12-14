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

import com.dvarahq.core.model.SpeechRequest;
import com.dvarahq.core.model.SpeechResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AzureOpenAiProviderSpeechTest {

    private MockRestServiceServer server;
    private AzureOpenAiProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://my-resource.openai.azure.com/openai");
        server = MockRestServiceServer.bindTo(builder).build();
        provider = new AzureOpenAiProvider(builder.build());
    }

    @Test
    void aDeploymentNamedAfterASpeechModelIsServed() {
        assertThat(provider.supportsSpeech("azure/tts-1")).isTrue();
        assertThat(provider.supportsSpeech("azure/gpt-4o-mini-tts")).isTrue();
        assertThat(provider.supportsSpeech("azure/gpt-4o")).isFalse();
        assertThat(provider.supportsSpeech("tts-1")).isFalse();
    }

    @Test
    void aCallGoesToTheDeploymentWithTheSpeechApiVersionAndNoModelInTheBody() throws Exception {
        server.expect(requestTo("https://my-resource.openai.azure.com/openai/deployments/gpt-4o-mini-tts/audio/speech"
                        + "?api-version=2025-03-01-preview"))
              .andExpect(method(HttpMethod.POST))
              .andExpect(jsonPath("$.model").doesNotExist())
              .andExpect(jsonPath("$.voice").value("alloy"))
              .andExpect(jsonPath("$.response_format").value("wav"))
              .andRespond(withSuccess(new byte[] {'R', 'I', 'F', 'F'}, MediaType.parseMediaType("audio/wav")));

        try (SpeechResponse audio = provider.speech(SpeechRequest.builder()
                .model("azure/gpt-4o-mini-tts").input("Hi").voice("alloy").responseFormat("wav").build())) {
            assertThat(audio.audio().readAllBytes()).hasSize(4);
        }
        server.verify();
    }
}
