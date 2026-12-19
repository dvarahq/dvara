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
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.OpenAiResponsesBody;
import com.dvarahq.server.v1.dto.ResponseRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Provider-run tools on /v1/responses: refused by default, sent on as they came when the workspace allows them, and a
 * remote MCP server only when it is this gateway's own MCP endpoint.
 */
class ResponsesHostedToolsTest {

    private static final String GATEWAY_MCP = "https://gw.example.com/mcp";

    private static ResponsesTools.HostedTools allow(String... types) {
        return new ResponsesTools.HostedTools(Set.of(types), GATEWAY_MCP);
    }

    private static ChatRequest governable(String body, ResponsesTools.HostedTools hosted) {
        ObjectNode raw = OpenAiResponsesBody.parse(body.getBytes(StandardCharsets.UTF_8));
        return ResponsesController.governable(raw, OpenAiResponsesBody.bind(raw, ResponseRequest.class), hosted);
    }

    private static String withTools(String tools) {
        return "{\"model\": \"gpt-5.5\", \"input\": \"What is the weather in Paris?\", \"tools\": " + tools + "}";
    }

    @Test
    void byDefault_aProviderRunTool_isRefusedAsBefore_andTheMessageNamesTheSetting() {
        assertThatThrownBy(() -> governable(withTools("[{\"type\": \"web_search\"}]"), ResponsesTools.HostedTools.NONE))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("UNSUPPORTED_CAPABILITY"))
                .hasMessageContaining("runs at the provider")
                .hasMessageContaining("web_search = \"disabled\"")
                .hasMessageContaining("responses.hosted_tools");
    }

    @Test
    void aTypeTheWorkspaceDoesNotList_isRefused_namingTheSettingThatWouldAllowIt() {
        assertThatThrownBy(() -> governable(withTools("[{\"type\": \"code_interpreter\", \"container\": {\"type\": \"auto\"}}]"),
                allow("web_search")))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("code_interpreter")
                .hasMessageContaining("listing code_interpreter in its setting responses.hosted_tools");
    }

    @Test
    void anAllowedType_goesOnUnchanged_andOnlyToAResponsesApi() throws Exception {
        String tools = "[{\"type\": \"web_search_preview\", \"search_context_size\": \"low\", "
                + "\"user_location\": {\"type\": \"approximate\", \"city\": \"Paris\"}}, "
                + "{\"type\": \"function\", \"name\": \"get_weather\", \"parameters\": {\"type\": \"object\"}}]";
        ChatRequest internal = governable(withTools(tools), allow("web_search"));

        assertThat(internal.getTools()).extracting(com.dvarahq.core.model.ToolDefinition::getName).containsExactly("get_weather");
        assertThat(internal.getResponsesApiOnly()).singleElement().asString()
                .startsWith(ResponsesTools.HOSTED_PREFIX + "web_search_preview")
                .contains("direct route to OpenAI or Azure OpenAI");
        JsonNode sent = new ObjectMapper().readTree(
                internal.getOpenAiResponses().governedJson(internal, "gpt-5.5", false));
        assertThat(sent.get("tools")).isEqualTo(new ObjectMapper().readTree(tools));
    }

    @ParameterizedTest
    @ValueSource(strings = {"computer_use_preview", "computer_use"})
    void computerUse_isRefusedWhateverTheWorkspaceAllows(String type) {
        assertThatThrownBy(() -> governable(withTools("[{\"type\": \"" + type + "\"}]"),
                allow("web_search", "file_search", "code_interpreter", "image_generation", "mcp")))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining(type)
                .hasMessageContaining("no setting allows it");
    }

    @Test
    void anMcpServerAtTheGatewaysOwnEndpoint_goesOn() {
        ChatRequest internal = governable(withTools("[{\"type\": \"mcp\", \"server_label\": \"dvara\", "
                + "\"server_url\": \"https://GW.example.com:443/mcp/crm\", \"require_approval\": \"never\"}]"), allow("mcp"));

        assertThat(internal.getResponsesApiOnly()).singleElement().asString().startsWith(ResponsesTools.HOSTED_PREFIX + "mcp");
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://evil.example.com/mcp", "http://gw.example.com/mcp", "https://gw.example.com:8443/mcp",
            "https://gw.example.com/mcpx", "https://gw.example.com/v1/mcp", "https://user@gw.example.com/mcp",
            "https://gw.example.com/mcp/../admin", "not a url"})
    void anMcpServerAnywhereElse_isRefused(String url) {
        assertThatThrownBy(() -> governable(withTools("[{\"type\": \"mcp\", \"server_label\": \"x\", \"server_url\": \""
                + url + "\"}]"), allow("mcp")))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("must be this gateway's own MCP endpoint");
    }

    @Test
    void anMcpServer_whenTheGatewayDoesNotKnowItsOwnEndpoint_isRefused_namingTheProperty() {
        assertThatThrownBy(() -> governable(withTools("[{\"type\": \"mcp\", \"server_label\": \"dvara\", "
                + "\"server_url\": \"https://gw.example.com/mcp\"}]"), new ResponsesTools.HostedTools(Set.of("mcp"), "")))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("dvara.llm-gateway.responses.gateway-mcp-url");
    }

    @Test
    void anOpenAiConnector_isNeverSentOn() {
        assertThatThrownBy(() -> governable(withTools("[{\"type\": \"mcp\", \"server_label\": \"drive\", "
                + "\"connector_id\": \"connector_googledrive\", \"authorization\": \"token\"}]"), allow("mcp")))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("connector_id");
    }

    @Test
    void theGatewaysEndpoint_withNoPath_meansSlashMcp() {
        assertThat(ResponsesTools.underGatewayMcp("https://gw.example.com/mcp", "https://gw.example.com")).isTrue();
        assertThat(ResponsesTools.underGatewayMcp("https://gw.example.com/other", "https://gw.example.com/")).isFalse();
        assertThat(ResponsesTools.underGatewayMcp("http://localhost:8080/mcp/", "http://localhost:8080/mcp")).isTrue();
    }
}
