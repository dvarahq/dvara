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

import java.util.List;

/** A call to a provider's web search API. The fields a provider does not take are null or empty. */
@Data
@Builder(toBuilder = true)
public class SearchRequest {
    /** The search model, such as {@code tavily/search} or {@code perplexity/search}. */
    private String model;
    /** What to search for, after the checks. */
    private String query;
    /** How many results to return at most; null leaves it to the provider. */
    private Integer maxResults;
    /** Only results from these domains, or any domain when empty. A domain covers its subdomains. */
    private List<String> includeDomains;
    /** Never results from these domains. A domain covers its subdomains. */
    private List<String> excludeDomains;
    /** Whether to ask for a short written answer as well, from a provider that writes one. */
    private boolean includeAnswer;
}
