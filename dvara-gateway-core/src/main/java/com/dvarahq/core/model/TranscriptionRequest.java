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

/**
 * A speech-to-text call: one audio file, and what the caller asked of the transcript. The audio is checked to be
 * audio before it gets here, and goes to the provider as sent; no text scanner can read it.
 */
@Data
@Builder(toBuilder = true)
public class TranscriptionRequest {

    /** The uploaded audio, its file name, and its media type as judged from its bytes. */
    public record AudioFile(byte[] bytes, String filename, String contentType) {
    }

    private String model;
    private AudioFile audio;
    /** The spoken language as an ISO-639-1 code, or null to let the model detect it. */
    private String language;
    /** Text that guides the model's spelling and style; it has passed the input checks. */
    private String prompt;
    private Double temperature;
}
