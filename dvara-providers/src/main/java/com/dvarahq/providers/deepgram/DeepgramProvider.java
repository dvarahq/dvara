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
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.TranscriptionRequest;
import com.dvarahq.core.model.TranscriptionResponse;
import com.dvarahq.core.provider.LlmProvider;
import com.dvarahq.core.provider.ProviderCapabilities;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.providers.support.CredentialInterceptor;
import com.dvarahq.providers.support.ProviderErrors;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriBuilder;

import java.math.BigDecimal;
import java.net.URI;
import java.util.List;

/**
 * Deepgram's pre-recorded speech to text ({@code POST /v1/listen}), asked for as {@code deepgram/<model>}, such as
 * {@code deepgram/nova-3}. It serves transcription only: no chat, no embeddings.
 *
 * <p>The audio goes as the request body, with its media type, and the key as {@code Authorization: Token}
 * (https://developers.deepgram.com/reference/speech-to-text/listen-pre-recorded). The response carries the audio's
 * length, which the call is metered by. Deepgram takes neither a prompt nor a temperature, so a call that sends
 * either is refused rather than sent without it.
 */
public class DeepgramProvider implements LlmProvider {

    static final String PREFIX = "deepgram/";

    private final RestClient restClient;

    public DeepgramProvider(SecretProvider secretProvider, String baseUrl, RestClient.Builder builder) {
        this(builder
                .baseUrl(baseUrl)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider.deepgram.api-key",
                        "Authorization", key -> "Token " + key))
                .build());
    }

    DeepgramProvider(RestClient restClient) {
        this.restClient = restClient;
    }

    @Override
    public String name() {
        return "deepgram";
    }

    @Override
    public boolean supports(ChatRequest request) {
        return false;
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        throw new UnsupportedOperationException("Chat not supported by provider: deepgram");
    }

    @Override
    public boolean supportsTranscription(String model) {
        return model != null && model.startsWith(PREFIX) && model.length() > PREFIX.length();
    }

    @Override
    public TranscriptionResponse transcribe(TranscriptionRequest request) {
        if (request.getPrompt() != null && !request.getPrompt().isBlank()) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY",
                    "Deepgram takes no prompt; send the request without one.");
        }
        if (request.getTemperature() != null) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY",
                    "Deepgram takes no temperature; send the request without one.");
        }
        String model = request.getModel().substring(PREFIX.length());
        TranscriptionRequest.AudioFile audio = request.getAudio();
        DgResponse dg = restClient.post()
                .uri(b -> listenUri(b, model, request.getLanguage()))
                .contentType(audio.contentType() != null
                        ? MediaType.parseMediaType(audio.contentType()) : MediaType.APPLICATION_OCTET_STREAM)
                .body(audio.bytes())
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal("Deepgram", res, "Deepgram transcription error");
                })
                .body(DgResponse.class);
        return toResponse(dg);
    }

    private static URI listenUri(UriBuilder b, String model, String language) {
        b.path("/v1/listen").queryParam("model", model).queryParam("smart_format", "true");
        if (language != null && !language.isBlank()) {
            b.queryParam("language", language);
        } else {
            b.queryParam("detect_language", "true");
        }
        return b.build();
    }

    static TranscriptionResponse toResponse(DgResponse dg) {
        String text = "";
        String language = null;
        if (dg != null && dg.getResults() != null && dg.getResults().getChannels() != null
                && !dg.getResults().getChannels().isEmpty()) {
            DgChannel channel = dg.getResults().getChannels().getFirst();
            language = channel.getDetectedLanguage();
            if (channel.getAlternatives() != null && !channel.getAlternatives().isEmpty()
                    && channel.getAlternatives().getFirst().getTranscript() != null) {
                text = channel.getAlternatives().getFirst().getTranscript();
            }
        }
        return TranscriptionResponse.builder()
                .text(text)
                .language(language)
                .durationSeconds(dg != null && dg.getMetadata() != null ? dg.getMetadata().getDuration() : null)
                .build();
    }

    @Override
    public ProviderCapabilities capabilities() {
        return new ProviderCapabilities(
                /* streaming */ false,
                /* vision */ false,
                /* tool calls */ false,
                /* structured outputs */ false,
                /* json mode */ false,
                /* batch */ false,
                /* streamed tool calls */ false,
                /* max context */ 0);
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class DgResponse {
        private DgMetadata metadata;
        private DgResults results;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class DgMetadata {
        private BigDecimal duration;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class DgResults {
        private List<DgChannel> channels;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class DgChannel {
        private List<DgAlternative> alternatives;
        @JsonProperty("detected_language") private String detectedLanguage;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class DgAlternative {
        private String transcript;
    }
}
