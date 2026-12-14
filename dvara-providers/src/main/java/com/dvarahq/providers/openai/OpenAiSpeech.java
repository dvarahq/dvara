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

import com.dvarahq.core.model.SpeechRequest;
import com.dvarahq.core.model.SpeechResponse;
import com.dvarahq.providers.support.ProviderErrors;
import com.dvarahq.providers.support.StreamTransport;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * OpenAI's speech API, as OpenAI and Azure OpenAI serve it. Only the fields the caller set are sent, so a model that
 * does not take one never sees it. The answer is the audio, handed back as a stream that is still open.
 */
final class OpenAiSpeech {

    private OpenAiSpeech() {
    }

    /** Whether {@code model}, without any routing prefix, is one of OpenAI's speech models. */
    static boolean isSpeechModel(String model) {
        return model != null && (model.equals("tts-1") || model.equals("tts-1-hd")
                || (model.startsWith("gpt-") && model.endsWith("-tts"))
                || (model.startsWith("gpt-") && model.contains("-tts-")));
    }

    static SpeechResponse speak(RestClient restClient, String label, String uri, Object[] uriVars,
                                SpeechRequest request, String bodyModel) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (bodyModel != null) {
            body.put("model", bodyModel);
        }
        body.put("input", request.getInput());
        body.put("voice", request.getVoice());
        if (request.getResponseFormat() != null) body.put("response_format", request.getResponseFormat());
        if (request.getSpeed() != null) body.put("speed", request.getSpeed());
        if (request.getInstructions() != null && !request.getInstructions().isBlank()) {
            body.put("instructions", request.getInstructions());
        }
        return restClient.post()
                .uri(uri, uriVars)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange((req, res) -> {
                    if (res.getStatusCode().isError()) {
                        throw ProviderErrors.refusal(label, res, label + " speech error");
                    }
                    MediaType type = res.getHeaders().getContentType();
                    InputStream audio = res.getBody();
                    return new SpeechResponse(type != null ? type.toString() : null, audio,
                            () -> StreamTransport.release(res, audio));
                }, false);
    }
}
