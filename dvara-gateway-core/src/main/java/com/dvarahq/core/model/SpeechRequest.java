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
package com.dvarahq.core.model;

import lombok.Builder;
import lombok.Data;

/** A call to a provider's text-to-speech API. The fields a model does not take are null. */
@Data
@Builder(toBuilder = true)
public class SpeechRequest {
    /** The speech model, such as {@code tts-1}, {@code gpt-4o-mini-tts} or {@code elevenlabs/eleven_multilingual_v2}. */
    private String model;
    /** The text to speak, after the checks. */
    private String input;
    /** The voice: a name such as {@code alloy}, or a provider's voice id. */
    private String voice;
    /** {@code mp3}, {@code opus}, {@code aac}, {@code flac}, {@code wav} or {@code pcm}; null leaves it to the provider. */
    private String responseFormat;
    /** How fast to speak, where 1.0 is normal; null leaves it to the provider. */
    private Double speed;
    /** How to speak (tone, accent, pace), for the models that take it. */
    private String instructions;
}
