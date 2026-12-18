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

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ModelListResponse {

    private String object;
    private List<ModelData> data;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ModelData {
        private String id;
        private String object;
        private long created;
        @JsonProperty("owned_by")
        private String ownedBy;
        private CapabilitiesDto capabilities;
    }

    @Data
    @Builder(toBuilder = true)
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CapabilitiesDto {
        @JsonProperty("supports_streaming")
        private boolean supportsStreaming;
        @JsonProperty("supports_vision")
        private boolean supportsVision;
        @JsonProperty("supports_tool_calls")
        private boolean supportsToolCalls;
        @JsonProperty("supports_structured_outputs")
        private boolean supportsStructuredOutputs;
        @JsonProperty("supports_json_mode")
        private boolean supportsJsonMode;
        @JsonProperty("max_context_tokens")
        private int maxContextTokens;
        /** The most tokens the model can produce in one answer; left out when no source knows it. */
        @JsonProperty("max_output_tokens")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private Integer maxOutputTokens;
        /** True for a model {@code /v1/moderations} serves; left out for every other model. */
        @JsonProperty("supports_moderation")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private Boolean supportsModeration;

        /** True for a model {@code /v1/images/generations} serves; left out for every other model. */
        @JsonProperty("supports_image_generation")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private Boolean supportsImageGeneration;

        /** True for a model {@code /v1/images/edits} serves; left out for every other model. */
        @JsonProperty("supports_image_edit")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private Boolean supportsImageEdit;

        /** True for a model {@code /v1/images/variations} serves; left out for every other model. */
        @JsonProperty("supports_image_variation")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private Boolean supportsImageVariation;

        /** True for a model {@code /v1/rerank} serves; left out for every other model. */
        @JsonProperty("supports_rerank")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private Boolean supportsRerank;

        /** True for a model {@code /v1/audio/speech} serves; left out for every other model. */
        @JsonProperty("supports_speech")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private Boolean supportsSpeech;

        /** True for a model {@code /v1/audio/transcriptions} serves; left out for every other model. */
        @JsonProperty("supports_transcription")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private Boolean supportsTranscription;

        /** True for a model {@code /v1/search} serves; left out for every other model. */
        @JsonProperty("supports_search")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private Boolean supportsSearch;

        /** True for a model {@code /v1/videos} serves; left out for every other model. */
        @JsonProperty("supports_video_generation")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private Boolean supportsVideoGeneration;

        /** True for a model {@code /v1/ocr} serves; left out for every other model. */
        @JsonProperty("supports_ocr")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private Boolean supportsOcr;

        /** True for a decision model {@code /v1/decisions} serves; left out for every other model. */
        @JsonProperty("supports_decisions")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private Boolean supportsDecisions;
    }
}