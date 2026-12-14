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

import com.dvarahq.core.model.TranscriptionRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AzureOpenAiProviderTranscriptionTest {

    private MockRestServiceServer server;
    private AzureOpenAiProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://example.openai.azure.com/openai");
        server = MockRestServiceServer.bindTo(builder).build();
        provider = new AzureOpenAiProvider(builder.build());
    }

    @Test
    void aDeploymentNamedAfterASpeechModelIsServed() {
        assertThat(provider.supportsTranscription("azure/whisper-1")).isTrue();
        assertThat(provider.supportsTranscription("azure/gpt-4o-transcribe")).isTrue();
        assertThat(provider.supportsTranscription("azure/gpt-4o")).isFalse();
        assertThat(provider.supportsTranscription("whisper-1")).as("only azure/ models").isFalse();
    }

    @Test
    void theDeploymentIsInThePath_andNotInTheBody() {
        server.expect(requestTo(
                        "https://example.openai.azure.com/openai/deployments/whisper-1/audio/transcriptions?api-version=2025-03-01-preview"))
              .andExpect(content().string(not(containsString("name=\"model\""))))
              .andExpect(content().string(containsString("verbose_json")))
              .andRespond(withSuccess("""
                      {"text": "Hello.", "language": "english", "duration": 2.5}
                      """, MediaType.APPLICATION_JSON));

        var heard = provider.transcribe(TranscriptionRequest.builder()
                .model("azure/whisper-1")
                .audio(new TranscriptionRequest.AudioFile(new byte[] {1, 2}, "a.mp3", "audio/mpeg"))
                .build());

        server.verify();
        assertThat(heard.getText()).isEqualTo("Hello.");
        assertThat(heard.getDurationSeconds()).isEqualByComparingTo("2.5");
    }
}
