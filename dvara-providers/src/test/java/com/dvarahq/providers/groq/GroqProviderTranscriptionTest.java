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
package com.dvarahq.providers.groq;

import com.dvarahq.core.model.TranscriptionRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class GroqProviderTranscriptionTest {

    private MockRestServiceServer server;
    private GroqProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://api.groq.com/openai/v1");
        server = MockRestServiceServer.bindTo(builder).build();
        provider = new GroqProvider(builder.build());
    }

    @Test
    void theWhisperModelsAreServedUnderTheGroqPrefix() {
        assertThat(provider.supportsTranscription("groq/whisper-large-v3")).isTrue();
        assertThat(provider.supportsTranscription("groq/whisper-large-v3-turbo")).isTrue();
        assertThat(provider.supportsTranscription("groq/llama-3.3-70b-versatile")).isFalse();
        assertThat(provider.supportsTranscription("whisper-large-v3")).isFalse();
    }

    @Test
    void theModelGoesWithoutItsPrefix_andTheLengthIsRead() {
        server.expect(requestTo("https://api.groq.com/openai/v1/audio/transcriptions"))
              .andExpect(content().string(containsString("whisper-large-v3-turbo")))
              .andExpect(content().string(org.hamcrest.Matchers.not(containsString("groq/"))))
              .andRespond(withSuccess("""
                      {"text": "Hola.", "language": "spanish", "duration": 1.2}
                      """, MediaType.APPLICATION_JSON));

        var heard = provider.transcribe(TranscriptionRequest.builder()
                .model("groq/whisper-large-v3-turbo")
                .audio(new TranscriptionRequest.AudioFile(new byte[] {1}, "a.flac", "audio/flac"))
                .build());

        server.verify();
        assertThat(heard.getLanguage()).isEqualTo("spanish");
        assertThat(heard.getDurationSeconds()).isEqualByComparingTo("1.2");
    }
}
