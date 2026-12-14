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
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.SpeechRequest;
import com.dvarahq.core.model.SpeechResponse;
import com.dvarahq.core.provider.AbstractLlmProvider;
import com.dvarahq.core.provider.ProviderCapabilities;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.providers.support.CredentialInterceptor;
import com.dvarahq.providers.support.ProviderErrors;
import com.dvarahq.providers.support.StreamTransport;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ElevenLabs, which serves text to speech only.
 *
 * <p>A model is named {@code elevenlabs/<model_id>}, such as {@code elevenlabs/eleven_multilingual_v2}, or by its
 * bare id when that starts with {@code eleven_}. {@code voice} is an ElevenLabs voice id. The call goes to the
 * streaming endpoint, so audio comes back as it is made. OpenAI's formats map to ElevenLabs' own: mp3 to
 * {@code mp3_44100_128}, opus to {@code opus_48000_128} and pcm to {@code pcm_24000}; aac, flac and wav are refused.
 * {@code speed} goes in {@code voice_settings}; {@code instructions} is refused, since ElevenLabs has no such field.
 * A chat call is refused, so this provider claims no chat model.
 */
public class ElevenLabsProvider extends AbstractLlmProvider {

    static final String PREFIX = "elevenlabs/";

    private static final Map<String, String> FORMATS = Map.of(
            "mp3", "mp3_44100_128",
            "opus", "opus_48000_128",
            "pcm", "pcm_24000");

    private final RestClient restClient;

    public ElevenLabsProvider(SecretProvider secretProvider, String baseUrl, RestClient.Builder builder) {
        super("elevenlabs");
        this.restClient = builder
                .baseUrl(baseUrl)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider.elevenlabs.api-key", "xi-api-key", key -> key))
                .build();
    }

    public ElevenLabsProvider(SecretProvider secretProvider, String baseUrl) {
        this(secretProvider, baseUrl, RestClient.builder());
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        throw new GatewayException("UNSUPPORTED_CAPABILITY", "ElevenLabs serves speech only, so it cannot answer a "
                + "chat call for '" + (request == null ? null : request.getModel())
                + "'. Send it to /v1/audio/speech, or route chat to another provider.");
    }

    @Override
    public boolean supportsSpeech(String model) {
        return model != null && (model.startsWith(PREFIX) || model.startsWith("eleven_"));
    }

    @Override
    public SpeechResponse speech(SpeechRequest request) {
        String model = request.getModel().startsWith(PREFIX)
                ? request.getModel().substring(PREFIX.length()) : request.getModel();
        String format = request.getResponseFormat() == null ? "mp3" : request.getResponseFormat();
        String outputFormat = FORMATS.get(format);
        if (outputFormat == null) {
            throw new GatewayException("INVALID_REQUEST", "ElevenLabs makes mp3, opus or pcm audio, not '"
                    + format + "'.");
        }
        if (request.getInstructions() != null && !request.getInstructions().isBlank()) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY",
                    "ElevenLabs takes no instructions; leave the field out, or choose a voice that speaks as wanted.");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("text", request.getInput());
        body.put("model_id", model);
        if (request.getSpeed() != null) {
            body.put("voice_settings", Map.of("speed", request.getSpeed()));
        }
        return restClient.post()
                .uri("/text-to-speech/{voice}/stream?output_format={format}", request.getVoice(), outputFormat)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange((req, res) -> {
                    if (res.getStatusCode().isError()) {
                        throw ProviderErrors.refusal("ElevenLabs", res, "ElevenLabs speech error");
                    }
                    MediaType type = res.getHeaders().getContentType();
                    InputStream audio = res.getBody();
                    return new SpeechResponse(type != null ? type.toString() : null, audio,
                            () -> StreamTransport.release(res, audio));
                }, false);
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
                /* max context */ 0);
    }

    @Override
    protected List<String> modelPrefixes() {
        return List.of();   // no chat model: a chat call never routes here by name
    }
}
