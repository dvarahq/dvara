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
package com.dvarahq.providers.deepgram;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.TranscriptionRequest;
import com.dvarahq.core.secret.SecretProvider;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class DeepgramProviderTest {

    private static final byte[] AUDIO = {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'A', 'V', 'E'};

    private static TranscriptionRequest.TranscriptionRequestBuilder request() {
        return TranscriptionRequest.builder()
                .model("deepgram/nova-3")
                .audio(new TranscriptionRequest.AudioFile(AUDIO, "call.wav", "audio/wav"));
    }

    private static DeepgramProvider provider(RestClient.Builder builder) {
        SecretProvider secrets = key -> Optional.of("dg-key").filter(k -> key.equals("provider.deepgram.api-key"));
        return new DeepgramProvider(secrets, "https://api.deepgram.com", builder);
    }

    @Test
    void itServesDeepgramModelsForTranscriptionOnly() {
        DeepgramProvider provider = provider(RestClient.builder());
        assertThat(provider.name()).isEqualTo("deepgram");
        assertThat(provider.supportsTranscription("deepgram/nova-3")).isTrue();
        assertThat(provider.supportsTranscription("deepgram/")).isFalse();
        assertThat(provider.supportsTranscription("whisper-1")).isFalse();
        assertThat(provider.supports(ChatRequest.builder().model("deepgram/nova-3").build())).isFalse();
    }

    @Test
    void theAudioIsTheBody_theKeyIsAToken_andTheLengthIsRead() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        DeepgramProvider provider = provider(builder);
        server.expect(requestTo(
                        "https://api.deepgram.com/v1/listen?model=nova-3&smart_format=true&detect_language=true"))
              .andExpect(method(HttpMethod.POST))
              .andExpect(header("Authorization", "Token dg-key"))
              .andExpect(header("Content-Type", "audio/wav"))
              .andExpect(content().bytes(AUDIO))
              .andRespond(withSuccess("""
                      {"metadata": {"duration": 25.933313},
                       "results": {"channels": [{"detected_language": "en",
                         "alternatives": [{"transcript": "Yeah, as much as it's worth celebrating.", "confidence": 0.99}]}]}}
                      """, MediaType.APPLICATION_JSON));

        var heard = provider.transcribe(request().build());

        server.verify();
        assertThat(heard.getText()).isEqualTo("Yeah, as much as it's worth celebrating.");
        assertThat(heard.getLanguage()).isEqualTo("en");
        assertThat(heard.getDurationSeconds()).isEqualByComparingTo("25.933313");
    }

    @Test
    void aNamedLanguageIsSent_insteadOfDetection() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        DeepgramProvider provider = provider(builder);
        server.expect(requestTo("https://api.deepgram.com/v1/listen?model=nova-3&smart_format=true&language=de"))
              .andRespond(withSuccess("{\"results\": {\"channels\": []}}", MediaType.APPLICATION_JSON));

        var heard = provider.transcribe(request().language("de").build());

        server.verify();
        assertThat(heard.getText()).isEmpty();
        assertThat(heard.getDurationSeconds()).isNull();
    }

    @Test
    void aPromptOrATemperatureIsRefused_ratherThanDropped() {
        DeepgramProvider provider = provider(RestClient.builder());
        assertThatThrownBy(() -> provider.transcribe(request().prompt("Names: Ana").build()))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("UNSUPPORTED_CAPABILITY"));
        assertThatThrownBy(() -> provider.transcribe(request().temperature(0.2).build()))
                .isInstanceOf(GatewayException.class);
    }
}
