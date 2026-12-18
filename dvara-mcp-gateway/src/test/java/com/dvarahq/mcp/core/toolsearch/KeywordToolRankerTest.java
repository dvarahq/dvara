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
package com.dvarahq.mcp.core.toolsearch;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class KeywordToolRankerTest {

    @Test
    void termsSplitCamelCase() {
        assertThat(KeywordToolRanker.terms("createIssue")).containsExactly("create", "issue");
    }

    @Test
    void termsDropTrailingPluralS() {
        assertThat(KeywordToolRanker.terms("issues")).containsExactly("issue");
    }

    @Test
    void termsDropStopWordsAndOneLetterWords() {
        assertThat(KeywordToolRanker.terms("please create the issue for me x"))
                .containsExactly("create", "issue");
    }

    @Test
    void rankPutsBestMatchFirstAndLeavesOutUnrelated() {
        List<String> documents = List.of(
                "send email message",
                "create issue tracker issue",
                "delete repository");
        assertThat(KeywordToolRanker.rank(documents, "create issue", 10)).containsExactly(1);
    }

    @Test
    void rankReturnsAtMostK() {
        List<String> documents = List.of("issue alpha", "issue beta", "issue gamma");
        assertThat(KeywordToolRanker.rank(documents, "issue", 2)).hasSize(2);
    }

    @Test
    void rankKeepsCatalogueOrderOnEqualScores() {
        List<String> documents = List.of("issue alpha", "issue beta", "issue gamma");
        assertThat(KeywordToolRanker.rank(documents, "issue", 10)).containsExactly(0, 1, 2);
    }

    @Test
    void rankEmptyQueryOrCatalogueIsEmpty() {
        assertThat(KeywordToolRanker.rank(List.of("create issue"), "", 10)).isEmpty();
        assertThat(KeywordToolRanker.rank(List.of(), "create issue", 10)).isEmpty();
    }
}
