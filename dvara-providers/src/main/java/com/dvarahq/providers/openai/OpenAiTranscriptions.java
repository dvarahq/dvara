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

import com.dvarahq.core.model.TranscriptionRequest;
import com.dvarahq.core.model.TranscriptionResponse;
import com.dvarahq.providers.support.ProviderErrors;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;

/**
 * Speech to text over OpenAI's Audio API ({@code /audio/transcriptions}), for the providers that serve it: OpenAI,
 * Azure OpenAI and Groq. The audio goes as a multipart file, as the caller sent it.
 *
 * <p>The gateway asks for {@code verbose_json} where the model returns it, because only that carries the language
 * and the audio's length, which the call is metered by; the caller still gets the format it asked for. The newer
 * models return {@code json} only, and report their usage in tokens, or in seconds.
 */
final class OpenAiTranscriptions {

    private OpenAiTranscriptions() {
    }

    /** Whether {@code model}, without any routing prefix, is one of OpenAI's speech-to-text models. */
    static boolean isTranscriptionModel(String model) {
        return model != null && (model.equals("whisper-1") || model.startsWith("gpt-4o-transcribe")
                || model.startsWith("gpt-4o-mini-transcribe"));
    }

    /** Whether the model returns {@code verbose_json}: the Whisper models do, the gpt-4o ones do not. */
    static boolean returnsVerboseJson(String model) {
        return model != null && (model.startsWith("whisper") || model.startsWith("distil-whisper"));
    }

    static TranscriptionResponse transcribe(RestClient restClient, String label, String uri, Object[] uriVars,
                                            TranscriptionRequest request, String bodyModel, boolean verbose) {
        // A plain multi-value map of parts: the form converter writes it, with no reactive types on the class path.
        MultiValueMap<String, Object> parts = new LinkedMultiValueMap<>();
        TranscriptionRequest.AudioFile audio = request.getAudio();
        String filename = audio.filename() != null && !audio.filename().isBlank() ? audio.filename() : "audio";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(audio.contentType() != null
                ? MediaType.parseMediaType(audio.contentType()) : MediaType.APPLICATION_OCTET_STREAM);
        parts.add("file", new HttpEntity<>(new ByteArrayResource(audio.bytes()) {
            @Override
            public String getFilename() {
                return filename;
            }
        }, headers));
        if (bodyModel != null) {
            parts.add("model", bodyModel);
        }
        textPart(parts, "language", request.getLanguage());
        textPart(parts, "prompt", request.getPrompt());
        textPart(parts, "temperature", request.getTemperature());
        parts.add("response_format", verbose ? "verbose_json" : "json");

        OaiTranscription oai = restClient.post()
                .uri(uri, uriVars)
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(parts)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(label, res, label + " transcription error");
                })
                .body(OaiTranscription.class);
        return toResponse(oai);
    }

    static TranscriptionResponse toResponse(OaiTranscription oai) {
        if (oai == null) {
            return TranscriptionResponse.builder().text("").build();
        }
        BigDecimal seconds = oai.getDuration();
        TranscriptionResponse.Usage tokens = null;
        OaiUsage u = oai.getUsage();
        if (u != null) {
            if ("duration".equals(u.getType()) && seconds == null) {
                seconds = u.getSeconds();
            } else if ("tokens".equals(u.getType())) {
                tokens = new TranscriptionResponse.Usage(u.getInputTokens(), u.getOutputTokens(), u.getTotalTokens());
            }
        }
        return TranscriptionResponse.builder()
                .text(oai.getText() != null ? oai.getText() : "")
                .language(oai.getLanguage())
                .durationSeconds(seconds)
                .usage(tokens)
                .build();
    }

    private static void textPart(MultiValueMap<String, Object> parts, String name, Object value) {
        if (value != null && !(value instanceof String s && s.isBlank())) {
            parts.add(name, String.valueOf(value));
        }
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class OaiTranscription {
        private String text;
        private String language;
        private BigDecimal duration;
        private OaiUsage usage;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class OaiUsage {
        private String type;
        private BigDecimal seconds;
        @JsonProperty("input_tokens") private int inputTokens;
        @JsonProperty("output_tokens") private int outputTokens;
        @JsonProperty("total_tokens") private int totalTokens;
    }
}
