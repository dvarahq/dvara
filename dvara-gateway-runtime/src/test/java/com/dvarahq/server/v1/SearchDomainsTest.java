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
package com.dvarahq.server.v1;

import com.dvarahq.core.exception.GatewayException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SearchDomainsTest {

    @Test
    void aDomainCoversItsSubdomains_butNotANameThatOnlyEndsTheSame() {
        SearchDomains d = SearchDomains.merge(List.of(), List.of(), List.of("example.com"), List.of());
        assertThat(d.allows("https://example.com/a")).isTrue();
        assertThat(d.allows("https://docs.example.com/a")).isTrue();
        assertThat(d.allows("https://badexample.com/a")).isFalse();
        assertThat(d.allows("https://example.org/a")).isFalse();
    }

    @Test
    void anExcludedDomainWins_andANonWebAddressIsNeverAllowed() {
        SearchDomains d = SearchDomains.merge(List.of(), List.of("ads.example.com"), List.of(), List.of());
        assertThat(d.allows("https://example.com/a")).isTrue();
        assertThat(d.allows("https://ads.example.com/a")).isFalse();
        assertThat(d.allows("https://x.ads.example.com/a")).isFalse();
        assertThat(d.allows("ftp://example.com/a")).isFalse();
        assertThat(d.allows("javascript:alert(1)")).isFalse();
        assertThat(d.allows(null)).isFalse();
    }

    @Test
    void theCallerAddsToTheGatewaysExclusions() {
        SearchDomains d = SearchDomains.merge(List.of(), List.of("a.example"), List.of(), List.of("b.example"));
        assertThat(d.exclude()).containsExactly("a.example", "b.example");
    }

    @Test
    void theCallerCanNarrowTheGatewaysInclusions_butNotWidenThem() {
        SearchDomains narrowed = SearchDomains.merge(List.of("example.com"), List.of(),
                List.of("docs.example.com", "evil.example"), List.of());
        assertThat(narrowed.include()).containsExactly("docs.example.com");

        SearchDomains gatewayOnly = SearchDomains.merge(List.of("example.com"), List.of(), List.of(), List.of());
        assertThat(gatewayOnly.include()).containsExactly("example.com");

        assertThatThrownBy(() -> SearchDomains.merge(List.of("example.com"), List.of(),
                List.of("evil.example"), List.of()))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("INVALID_REQUEST"))
                .hasMessageContaining("evil.example");
    }

    @Test
    void namesAreNormalised_andAnythingThatIsNoDomainIsRefused() {
        assertThat(SearchDomains.normalize(List.of(" Example.COM. ", "*.docs.example.org", "example.com"), "f"))
                .containsExactly("example.com", "docs.example.org");
        for (String bad : List.of("https://example.com", "example.com/path", "exa mple.com", "", "-x.com")) {
            assertThatThrownBy(() -> SearchDomains.normalize(List.of(bad), "include_domains"))
                    .as(bad)
                    .isInstanceOf(GatewayException.class)
                    .hasMessageContaining("include_domains");
        }
    }
}
