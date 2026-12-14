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
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** The body of {@code POST /v1/search}. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SearchCreateRequest {

    /** The search model, such as {@code tavily/search} or {@code perplexity/search}. */
    @NotBlank(message = "model is required")
    private String model;

    @NotBlank(message = "query is required")
    private String query;

    @Min(value = 1, message = "max_results must be at least 1")
    @Max(value = 50, message = "max_results must be at most 50")
    @JsonProperty("max_results")
    private Integer maxResults;

    /** Only results from these domains. A domain covers its subdomains. */
    @JsonProperty("include_domains")
    private List<String> includeDomains;

    /** Never results from these domains. A domain covers its subdomains. */
    @JsonProperty("exclude_domains")
    private List<String> excludeDomains;

    /** Whether to ask for a short written answer as well, from a provider that writes one. */
    @JsonProperty("include_answer")
    private Boolean includeAnswer;
}
