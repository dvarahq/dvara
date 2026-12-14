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

import java.util.List;

/**
 * What a web search returned: the results, best first, and a short written answer when one was asked for and the
 * provider writes one.
 *
 * @param results   the results, best first; never null
 * @param answer    the written answer, or null
 * @param citations the URLs the answer draws on, or empty
 */
public record SearchResponse(List<Result> results, String answer, List<String> citations) {

    public SearchResponse {
        results = results == null ? List.of() : List.copyOf(results);
        citations = citations == null ? List.of() : List.copyOf(citations);
    }

    /**
     * One result.
     *
     * @param title       the page's title
     * @param url         the page's address
     * @param snippet     the text the provider quotes from the page
     * @param score       how relevant the provider rates it, or null when it gives no score
     * @param publishedAt when the page was published, as the provider writes it, or null
     */
    public record Result(String title, String url, String snippet, Double score, String publishedAt) {

        /** The same result with another snippet. */
        public Result withSnippet(String text) {
            return new Result(title, url, text, score, publishedAt);
        }
    }
}
