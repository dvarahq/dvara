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
package com.dvarahq.server.v1.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** The body of {@code POST /v1/audio/speech}, in OpenAI's shape. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SpeechCreateRequest {

    @NotBlank(message = "model is required")
    private String model;

    @NotBlank(message = "input is required")
    private String input;

    @NotBlank(message = "voice is required")
    private String voice;

    @JsonProperty("response_format")
    private String responseFormat;

    private Double speed;
    private String instructions;

    /**
     * Declared so a request for server-sent events is seen and refused, rather than answered with raw audio as if
     * it had not asked. The audio itself always streams as it arrives.
     */
    @JsonProperty("stream_format")
    private String streamFormat;
}
