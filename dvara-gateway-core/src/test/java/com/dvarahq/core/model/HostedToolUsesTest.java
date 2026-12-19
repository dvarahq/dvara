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

import com.dvarahq.core.metering.UsageUnits;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The tools a provider ran itself, read from a Responses API answer for the audit record and the usage row. */
class HostedToolUsesTest {

    static final String ANSWER = """
            {"id":"resp_1","status":"completed","output":[
              {"type":"web_search_call","id":"ws_1","status":"completed",
               "action":{"type":"search","query":"weather in Paris","sources":[{"url":"https://a"},{"url":"https://b"}]}},
              {"type":"web_search_call","id":"ws_2","status":"completed",
               "action":{"type":"open_page","url":"https://example.com/forecast"}},
              {"type":"file_search_call","id":"fs_1","status":"completed","queries":["refund policy"],
               "results":[{"file_id":"f1"},{"file_id":"f2"},{"file_id":"f3"}]},
              {"type":"code_interpreter_call","id":"ci_1","status":"completed","code":"print(1+1)",
               "container_id":"cntr_1","outputs":[{"type":"logs","logs":"2"}]},
              {"type":"image_generation_call","id":"ig_1","status":"completed","result":"aGVsbG8="},
              {"type":"mcp_list_tools","id":"ml_1","server_label":"dvara","tools":[{"name":"a"},{"name":"b"}]},
              {"type":"mcp_call","id":"mc_1","server_label":"dvara","name":"lookup","arguments":"{\\"id\\":7}",
               "output":"secret result"},
              {"type":"message","id":"msg_1","role":"assistant","content":[{"type":"output_text","text":"Sunny"}]}],
             "usage":{"input_tokens":100,"output_tokens":20,"total_tokens":120}}
            """;

    private static JsonNode answer() throws Exception {
        return new ObjectMapper().readTree(ANSWER);
    }

    @Test
    void eachUse_isDescribedByWhatIdentifiesIt_neverByWhatItReadOrReturned() throws Exception {
        List<Map<String, Object>> uses = HostedToolUses.read(answer().path("output"));

        assertThat(uses).hasSize(7);
        assertThat(uses.get(0)).containsEntry("type", "web_search_call").containsEntry("action", "search")
                .containsEntry("query_sha256", sha256("weather in Paris")).containsEntry("sources", 2)
                .doesNotContainValue("weather in Paris");
        assertThat(uses.get(1)).containsEntry("action", "open_page").containsEntry("url", "https://example.com/forecast");
        assertThat(uses.get(2)).containsEntry("queries_sha256", List.of(sha256("refund policy"))).containsEntry("results", 3);
        assertThat(uses.get(3)).containsEntry("code_sha256", sha256("print(1+1)")).containsEntry("code_length", 10)
                .containsEntry("container_id", "cntr_1").doesNotContainKey("code");
        assertThat(uses.get(4)).containsEntry("result_sha256", sha256("aGVsbG8=")).doesNotContainKey("result");
        assertThat(uses.get(5)).containsEntry("server_label", "dvara").containsEntry("tools", 2);
        assertThat(uses.get(6)).containsEntry("server_label", "dvara").containsEntry("name", "lookup")
                .containsEntry("args_hash", sha256("{\"id\":7}")).doesNotContainKey("output");
    }

    @Test
    void counts_areByItemType() throws Exception {
        assertThat(HostedToolUses.counts(HostedToolUses.read(answer().path("output"))))
                .containsExactly(Map.entry("web_search_call", 2), Map.entry("file_search_call", 1),
                        Map.entry("code_interpreter_call", 1), Map.entry("image_generation_call", 1),
                        Map.entry("mcp_list_tools", 1), Map.entry("mcp_call", 1));
    }

    @Test
    void theResponsesUsage_countsTheUsesOnItsUnits() throws Exception {
        ChatResponse.Usage usage = OpenAiResponsesBody.responseUsage(answer());

        assertThat(usage.getTotalTokens()).isEqualTo(120);
        assertThat(usage.getUnits().hostedToolCalls()).containsEntry("web_search_call", 2).containsEntry("mcp_call", 1);
        assertThat(usage.getUnits().asMap()).containsKey("hosted_tool_calls");
    }

    @Test
    void anAnswerWithNoProviderRunTool_hasNoUnits_asBefore() throws Exception {
        ChatResponse.Usage usage = OpenAiResponsesBody.responseUsage(new ObjectMapper().readTree("""
                {"output":[{"type":"message","content":[]}],"usage":{"input_tokens":1,"output_tokens":2,"total_tokens":3}}
                """));

        assertThat(usage.getUnits()).isNull();
        assertThat(OpenAiResponsesBody.responseUsage(new ObjectMapper().readTree("{\"output\":[]}"))).isNull();
    }

    @Test
    void unitsWithOnlyHostedToolCalls_areNotEmpty_andOlderUnitsHaveNone() {
        assertThat(UsageUnits.NONE.withHostedToolCalls(Map.of("web_search_call", 1)).isEmpty()).isFalse();
        assertThat(UsageUnits.NONE.hostedToolCalls()).isEmpty();
        assertThat(UsageUnits.ofPages(2).asMap()).doesNotContainKey("hosted_tool_calls");
        assertThat(UsageUnits.NONE.withHostedToolCalls(Map.of())).isSameAs(UsageUnits.NONE);
    }

    private static String sha256(String s) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
}
