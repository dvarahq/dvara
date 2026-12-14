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
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Positive;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** A rerank request in Cohere's shape: a query and the documents to order by how well each answers it. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class RerankRequest {

    @NotBlank(message = "model is required")
    private String model;

    @NotBlank(message = "query is required")
    private String query;

    /** The documents, as strings. A result's index points into this list. */
    @NotEmpty(message = "documents is required")
    private List<String> documents;

    /** How many results to return, most relevant first; all when left out. */
    @Positive(message = "top_n must be positive")
    @JsonProperty("top_n")
    private Integer topN;

    /** Whether each result carries its document's text as well as its index. */
    @JsonProperty("return_documents")
    private Boolean returnDocuments;
}
