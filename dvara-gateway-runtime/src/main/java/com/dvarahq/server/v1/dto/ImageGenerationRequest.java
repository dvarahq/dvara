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

/** The body of {@code POST /v1/images/generations}, in OpenAI's shape. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ImageGenerationRequest {

    /** The image model; {@code dall-e-2} when left out, as on OpenAI. */
    private String model;

    @NotBlank(message = "prompt is required")
    private String prompt;

    private Integer n;
    private String size;
    private String quality;
    private String style;

    @JsonProperty("response_format")
    private String responseFormat;

    @JsonProperty("output_format")
    private String outputFormat;

    private String background;
    private String user;

    /**
     * Declared so a request for streamed partial images is seen and refused, rather than answered as if it had
     * not asked.
     */
    private Boolean stream;
}
