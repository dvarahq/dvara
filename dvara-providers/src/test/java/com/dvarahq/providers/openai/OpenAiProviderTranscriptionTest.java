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
import com.dvarahq.core.model.TranscriptionRequest;
import com.dvarahq.core.model.TranscriptionResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class OpenAiProviderTranscriptionTest {

    private MockRestServiceServer server;
    private OpenAiProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://api.openai.com/v1");
        server = MockRestServiceServer.bindTo(builder).build();
        provider = new OpenAiProvider(builder.build());
    }

    static TranscriptionRequest.TranscriptionRequestBuilder request(String model) {
        return TranscriptionRequest.builder()
                .model(model)
                .audio(new TranscriptionRequest.AudioFile(new byte[] {'R', 'I', 'F', 'F'}, "call.wav", "audio/wav"));
    }

    @Test
    void onlyTheSpeechToTextModelsAreServed() {
        assertThat(provider.supportsTranscription("whisper-1")).isTrue();
        assertThat(provider.supportsTranscription("gpt-4o-transcribe")).isTrue();
        assertThat(provider.supportsTranscription("gpt-4o-mini-transcribe")).isTrue();
        assertThat(provider.supportsTranscription("gpt-4o")).isFalse();
        assertThat(provider.supportsTranscription("tts-1")).isFalse();
        assertThat(provider.supportsTranscription(null)).isFalse();
    }

    @Test
    void whisperIsAskedForVerboseJson_soTheLanguageAndLengthAreKnown() {
        server.expect(requestTo("https://api.openai.com/v1/audio/transcriptions"))
              .andExpect(method(HttpMethod.POST))
              .andExpect(header("Content-Type", startsWith("multipart/form-data")))
              .andExpect(content().string(containsString("name=\"file\"; filename=\"call.wav\"")))
              .andExpect(content().string(containsString("name=\"model\"")))
              .andExpect(content().string(containsString("verbose_json")))
              .andExpect(content().string(containsString("name=\"prompt\"")))
              .andExpect(content().string(containsString("name=\"language\"")))
              .andRespond(withSuccess("""
                      {"task": "transcribe", "language": "english", "duration": 8.47,
                       "text": "The quick brown fox.", "segments": []}
                      """, MediaType.APPLICATION_JSON));

        TranscriptionResponse heard = provider.transcribe(request("whisper-1")
                .prompt("Names: Ana, Bo.").language("en").build());

        server.verify();
        assertThat(heard.getText()).isEqualTo("The quick brown fox.");
        assertThat(heard.getLanguage()).isEqualTo("english");
        assertThat(heard.getDurationSeconds()).isEqualByComparingTo(new BigDecimal("8.47"));
        assertThat(heard.getUsage()).isNull();
    }

    @Test
    void aGpt4oModelIsAskedForJson_andItsTokensAreRead() {
        server.expect(requestTo("https://api.openai.com/v1/audio/transcriptions"))
              .andExpect(content().string(not(containsString("verbose_json"))))
              .andExpect(content().string(not(containsString("name=\"prompt\""))))
              .andRespond(withSuccess("""
                      {"text": "Hello.",
                       "usage": {"type": "tokens", "input_tokens": 14, "output_tokens": 45, "total_tokens": 59}}
                      """, MediaType.APPLICATION_JSON));

        TranscriptionResponse heard = provider.transcribe(request("gpt-4o-transcribe").build());

        server.verify();
        assertThat(heard.getText()).isEqualTo("Hello.");
        assertThat(heard.getUsage()).isEqualTo(new TranscriptionResponse.Usage(14, 45, 59));
        assertThat(heard.getDurationSeconds()).isNull();
    }

    @Test
    void aLengthReportedAsUsageInSeconds_isRead() {
        server.expect(requestTo("https://api.openai.com/v1/audio/transcriptions"))
              .andRespond(withSuccess("""
                      {"text": "Hi.", "usage": {"type": "duration", "seconds": 3}}
                      """, MediaType.APPLICATION_JSON));

        TranscriptionResponse heard = provider.transcribe(request("gpt-4o-mini-transcribe").build());

        assertThat(heard.getDurationSeconds()).isEqualByComparingTo("3");
        assertThat(heard.getUsage()).isNull();
    }

    @Test
    void anUpstreamRefusalIsAGatewayError() {
        server.expect(requestTo("https://api.openai.com/v1/audio/transcriptions"))
              .andRespond(withBadRequest().body("{\"error\":{\"message\":\"Invalid file format.\"}}")
                      .contentType(MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> provider.transcribe(request("whisper-1").build()))
                .isInstanceOf(GatewayException.class);
    }
}
