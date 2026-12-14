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
package com.dvarahq.providers.openai;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.SpeechRequest;
import com.dvarahq.core.model.SpeechResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class OpenAiProviderSpeechTest {

    private MockRestServiceServer server;
    private OpenAiProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://api.openai.com/v1");
        server = MockRestServiceServer.bindTo(builder).build();
        provider = new OpenAiProvider(builder.build());
    }

    @Test
    void onlyTheSpeechModelsAreServed() {
        assertThat(provider.supportsSpeech("tts-1")).isTrue();
        assertThat(provider.supportsSpeech("tts-1-hd")).isTrue();
        assertThat(provider.supportsSpeech("gpt-4o-mini-tts")).isTrue();
        assertThat(provider.supportsSpeech("gpt-4o-mini-tts-2025-12-15")).isTrue();
        assertThat(provider.supportsSpeech("gpt-4o")).isFalse();
        assertThat(provider.supportsSpeech("gpt-4o-transcribe")).isFalse();
        assertThat(provider.supportsSpeech(null)).isFalse();
    }

    @Test
    void aCallSendsOnlyTheFieldsSetAndHandsBackTheAudioStream() throws Exception {
        server.expect(requestTo("https://api.openai.com/v1/audio/speech"))
              .andExpect(method(HttpMethod.POST))
              .andExpect(jsonPath("$.model").value("gpt-4o-mini-tts"))
              .andExpect(jsonPath("$.input").value("Hello"))
              .andExpect(jsonPath("$.voice").value("coral"))
              .andExpect(jsonPath("$.instructions").value("Speak calmly"))
              .andExpect(jsonPath("$.speed").doesNotExist())
              .andExpect(jsonPath("$.response_format").doesNotExist())
              .andRespond(withSuccess(new byte[] {'I', 'D', '3'}, MediaType.parseMediaType("audio/mpeg")));

        try (SpeechResponse audio = provider.speech(SpeechRequest.builder()
                .model("gpt-4o-mini-tts").input("Hello").voice("coral").instructions("Speak calmly").build())) {
            assertThat(audio.contentType()).isEqualTo("audio/mpeg");
            assertThat(audio.audio().readAllBytes()).containsExactly('I', 'D', '3');
        }
        server.verify();
    }

    @Test
    void anUpstreamRefusalIsAGatewayError() {
        server.expect(requestTo("https://api.openai.com/v1/audio/speech"))
              .andRespond(withBadRequest().body("{\"error\":{\"message\":\"bad voice\"}}")
                      .contentType(MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> provider.speech(SpeechRequest.builder()
                .model("tts-1").input("x").voice("nobody").build()))
                .isInstanceOf(GatewayException.class);
    }
}
