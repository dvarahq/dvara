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
package com.dvarahq.providers.elevenlabs;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.SpeechRequest;
import com.dvarahq.core.model.SpeechResponse;
import com.dvarahq.core.secret.SecretProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class ElevenLabsProviderTest {

    private MockRestServiceServer server;
    private ElevenLabsProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        SecretProvider secrets = name -> "provider.elevenlabs.api-key".equals(name) ? Optional.of("el-key") : Optional.empty();
        provider = new ElevenLabsProvider(secrets, "https://api.elevenlabs.io/v1", builder);
    }

    @Test
    void itSpeaksElevenLabsModelsAndClaimsNoChat() {
        assertThat(provider.supportsSpeech("elevenlabs/eleven_multilingual_v2")).isTrue();
        assertThat(provider.supportsSpeech("eleven_flash_v2_5")).isTrue();
        assertThat(provider.supportsSpeech("tts-1")).isFalse();
        assertThat(provider.supports(ChatRequest.builder().model("eleven_flash_v2_5").build())).isFalse();
        assertThatThrownBy(() -> provider.chat(ChatRequest.builder().model("eleven_flash_v2_5").build()))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("UNSUPPORTED_CAPABILITY"));
    }

    @Test
    void aCallStreamsFromTheVoiceWithTheKeyHeaderAndTheMappedFormat() throws Exception {
        server.expect(requestTo("https://api.elevenlabs.io/v1/text-to-speech/JBFqnCBsd6RMkjVDRZzb/stream"
                        + "?output_format=pcm_24000"))
              .andExpect(method(HttpMethod.POST))
              .andExpect(header("xi-api-key", "el-key"))
              .andExpect(jsonPath("$.text").value("Hello"))
              .andExpect(jsonPath("$.model_id").value("eleven_multilingual_v2"))
              .andExpect(jsonPath("$.voice_settings.speed").value(1.1))
              .andRespond(withSuccess(new byte[] {0, 1, 2, 3}, MediaType.parseMediaType("audio/pcm")));

        try (SpeechResponse audio = provider.speech(SpeechRequest.builder()
                .model("elevenlabs/eleven_multilingual_v2").input("Hello").voice("JBFqnCBsd6RMkjVDRZzb")
                .responseFormat("pcm").speed(1.1).build())) {
            assertThat(audio.contentType()).isEqualTo("audio/pcm");
            assertThat(audio.audio().readAllBytes()).containsExactly(0, 1, 2, 3);
        }
        server.verify();
    }

    @Test
    void mp3IsTheDefault() throws Exception {
        server.expect(requestTo("https://api.elevenlabs.io/v1/text-to-speech/v1/stream?output_format=mp3_44100_128"))
              .andExpect(jsonPath("$.voice_settings").doesNotExist())
              .andRespond(withSuccess(new byte[] {9}, MediaType.parseMediaType("audio/mpeg")));

        try (SpeechResponse audio = provider.speech(SpeechRequest.builder()
                .model("eleven_flash_v2_5").input("x").voice("v1").build())) {
            assertThat(audio.audio().readAllBytes()).containsExactly(9);
        }
        server.verify();
    }

    @Test
    void aFormatOrFieldElevenLabsLacksIsRefusedBeforeTheCall() {
        assertThatThrownBy(() -> provider.speech(SpeechRequest.builder()
                .model("eleven_flash_v2_5").input("x").voice("v").responseFormat("flac").build()))
                .isInstanceOf(GatewayException.class).hasMessageContaining("flac");
        assertThatThrownBy(() -> provider.speech(SpeechRequest.builder()
                .model("eleven_flash_v2_5").input("x").voice("v").instructions("whisper").build()))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("UNSUPPORTED_CAPABILITY"));
        server.verify();
    }

    @Test
    void anUpstreamRefusalIsAGatewayError() {
        server.expect(requestTo("https://api.elevenlabs.io/v1/text-to-speech/v/stream?output_format=mp3_44100_128"))
              .andRespond(withStatus(org.springframework.http.HttpStatus.UNAUTHORIZED)
                      .body("{\"detail\":{\"status\":\"invalid_api_key\"}}").contentType(MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> provider.speech(SpeechRequest.builder()
                .model("eleven_flash_v2_5").input("x").voice("v").build()))
                .isInstanceOf(GatewayException.class);
    }
}
