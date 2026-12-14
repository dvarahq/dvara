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

import java.math.BigDecimal;

/**
 * What a provider transcribed: the text, the language it heard, how long the audio was where the provider said,
 * and the tokens where the model bills in them.
 */
@Data
@Builder(toBuilder = true)
public class TranscriptionResponse {

    /** Tokens a token-billed transcription model reported; null for a model billed by the second. */
    public record Usage(int inputTokens, int outputTokens, int totalTokens) {
    }

    private String text;
    private String language;
    /** The audio's length in seconds as the provider reported it, or null when it reported none. */
    private BigDecimal durationSeconds;
    private Usage usage;
}
