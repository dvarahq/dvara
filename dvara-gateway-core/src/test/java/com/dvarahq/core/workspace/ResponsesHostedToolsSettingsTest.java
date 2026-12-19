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
package com.dvarahq.core.workspace;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The workspace setting that allows provider-run tools on /v1/responses, as every writer and the gateway read it. */
class ResponsesHostedToolsSettingsTest {

    @Test
    void unsetOrEmpty_allowsNone() {
        assertThat(ResponsesHostedToolsSettings.allowed(null)).isEmpty();
        assertThat(ResponsesHostedToolsSettings.allowed("")).isEmpty();
        assertThat(ResponsesHostedToolsSettings.allowed(List.of())).isEmpty();
        assertThat(ResponsesHostedToolsSettings.problems(null)).isEmpty();
        assertThat(ResponsesHostedToolsSettings.canonical(null)).isNull();
    }

    @Test
    void aListOrAString_isRead_trimmedAndInLowerCase() {
        assertThat(ResponsesHostedToolsSettings.allowed(List.of(" Web_Search ", "mcp")))
                .containsExactlyInAnyOrder("web_search", "mcp");
        assertThat(ResponsesHostedToolsSettings.allowed("file_search, code_interpreter image_generation"))
                .containsExactlyInAnyOrder("file_search", "code_interpreter", "image_generation");
        assertThat(ResponsesHostedToolsSettings.canonical("mcp,web_search_preview"))
                .containsExactly("web_search", "mcp");
    }

    @Test
    void everyWebSearchVariant_fallsUnderWebSearch() {
        assertThat(ResponsesHostedToolsSettings.settingFor("web_search_preview_2025_03_11")).isEqualTo("web_search");
        assertThat(ResponsesHostedToolsSettings.settingFor("mcp")).isEqualTo("mcp");
        assertThat(ResponsesHostedToolsSettings.settingFor("computer_use_preview")).isNull();
        assertThat(ResponsesHostedToolsSettings.settingFor("shell")).isNull();
    }

    @Test
    void computerUse_andUnknownTypes_areNeverAllowed_andWritersAreTold() {
        assertThat(ResponsesHostedToolsSettings.allowed(List.of("computer_use_preview", "webserch")))
                .isEmpty();
        assertThat(ResponsesHostedToolsSettings.neverAllowed("computer_use_preview")).isTrue();
        assertThat(ResponsesHostedToolsSettings.problems(List.of("computer_use_preview", "webserch", "mcp")))
                .hasSize(2)
                .anySatisfy(p -> assertThat(p).contains("computer-use tool is never allowed"))
                .anySatisfy(p -> assertThat(p).contains("'webserch'").contains("web_search, file_search"));
        assertThat(ResponsesHostedToolsSettings.problems(7)).singleElement().asString()
                .contains("must be a list");
    }
}
