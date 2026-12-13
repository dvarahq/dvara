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
package com.dvarahq.mcp.server.web;

import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.mcp.core.filter.McpConsentFilter;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * On the native {@code /mcp}, a call that needs consent is answered as MCP's URL elicitation error: code
 * {@code -32042} and the consent page as one {@code url}-mode elicitation in {@code data.elicitations}, so a client
 * that supports it opens the page for the user. Any other refusal keeps its own answer.
 */
class NativeMcpConsentElicitationTest {

    private static McpResponse consent() {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("message", "Allow this client to use the tool search on notes for you first: open the consent page.");
        error.put(McpConsentFilter.CONSENT_URL, "https://fd.example.com/mcp-consent?provider=okta&client_id=c");
        error.put(McpConsentFilter.ELICITATION_ID, "e-1");
        return McpResponse.builder().httpStatus(403).errorCode(McpConsentFilter.CONSENT_REQUIRED)
                .errorMessage((String) error.get("message")).body(Map.of("error", error)).build();
    }

    @Test
    void aConsentRefusal_isAUrlElicitationError() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("dvara_code", McpConsentFilter.CONSENT_REQUIRED);
        JSONRPCResponse answer = DvaraNativeMcpHandler.consentRequired(7, consent(), data);

        assertThat(answer).isNotNull();
        assertThat(answer.id()).isEqualTo(7);
        assertThat(answer.error().code()).isEqualTo(-32042);
        assertThat(answer.error().message()).contains("open the consent page");
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) answer.error().data();
        assertThat(d).containsEntry("dvara_code", McpConsentFilter.CONSENT_REQUIRED)
                .containsEntry(McpConsentFilter.CONSENT_URL, "https://fd.example.com/mcp-consent?provider=okta&client_id=c");
        assertThat(d.get("elicitations")).isEqualTo(List.of(Map.of(
                "mode", "url",
                "elicitationId", "e-1",
                "url", "https://fd.example.com/mcp-consent?provider=okta&client_id=c",
                "message", "Allow this client to use the tool search on notes for you first: open the consent page.")));
    }

    @Test
    void anyOtherRefusal_isLeftAlone() {
        McpResponse policy = McpResponse.builder().httpStatus(403).errorCode("MCP_POLICY_DENIED")
                .body(Map.of("error", Map.of("message", "no"))).build();
        McpResponse unavailable = McpResponse.builder().httpStatus(403).errorCode(McpConsentFilter.CONSENT_UNAVAILABLE)
                .body(Map.of("error", Map.of("message", "no page"))).build();

        assertThat(DvaraNativeMcpHandler.consentRequired(1, policy, new LinkedHashMap<>())).isNull();
        assertThat(DvaraNativeMcpHandler.consentRequired(1, unavailable, new LinkedHashMap<>())).isNull();
    }
}
