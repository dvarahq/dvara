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
package com.dvarahq.mcp.core.upstream;

import com.dvarahq.gateway.core.mcp.McpResponse;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** How a native upstream's result becomes a response. */
class NativeMcpToolResultTest {

    @Test
    void aToolResultMarkedAsAnErrorIsServedAsAResultTheModelCanRead() {
        Map<String, Object> body = Map.of(
                "content", List.of(Map.of("type", "text", "text", "file not found: report.csv")),
                "isError", true);

        McpResponse response = NativeMcpUpstreamConnector.resultResponse(body, 12);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(response.getErrorCode()).isNull();
        assertThat(response.getBody()).isEqualTo(body);
    }

    @Test
    void theResponseSizeIsTheSerializedResult() {
        Map<String, Object> body = Map.of("content", List.of(Map.of("type", "text", "text", "ok")), "isError", false);

        assertThat(NativeMcpUpstreamConnector.resultResponse(body, 3).getResponseBytes()).isGreaterThan(20);
    }

    /** A JSON-RPC error the upstream answered with is passed back, not reported as an unreachable server. */
    @Test
    @SuppressWarnings("unchecked")
    void anUpstreamJsonRpcErrorIsTheUpstreamsAnswer() {
        var error = new io.modelcontextprotocol.spec.McpError(new io.modelcontextprotocol.spec.McpSchema
                .JSONRPCResponse.JSONRPCError(-32602, "Unknown tool: invalid_tool_name", "Tool not found: x"));

        var answer = NativeMcpUpstreamConnector.upstreamAnswer(error);
        McpResponse response = NativeMcpUpstreamConnector.upstreamErrorResponse(answer, 5);

        assertThat(response.getHttpStatus()).isEqualTo(400);
        assertThat(response.getErrorCode()).isEqualTo("mcp_upstream_rejected");
        Map<String, Object> body = (Map<String, Object>) response.getBody().get("error");
        assertThat((Map<String, Object>) body.get("upstream_error"))
                .containsEntry("code", -32602).containsEntry("data", "Tool not found: x");
    }

    /** An upstream error that is not about the request is still the upstream failing, not unavailability. */
    @Test
    void anUpstreamInternalErrorIsAnUpstreamError() {
        var answer = new io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse.JSONRPCError(-32603, "boom", null);

        McpResponse response = NativeMcpUpstreamConnector.upstreamErrorResponse(answer, 5);

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("mcp_upstream_error");
        // The server wrote this text and often echoes the arguments; the caller gets it, the audit does not.
        assertThat(response.getErrorMessage()).contains("boom");
        assertThat(response.isErrorMessageQuotesContent()).isTrue();
    }

    /** A session that could not start got no answer to the call; that stays unavailable. */
    @Test
    void aFailedInitializeIsNotAnAnswer() {
        var inner = new io.modelcontextprotocol.spec.McpError(new io.modelcontextprotocol.spec.McpSchema
                .JSONRPCResponse.JSONRPCError(-32602, "Unsupported protocol version", null));

        assertThat(NativeMcpUpstreamConnector.upstreamAnswer(
                new RuntimeException("Client failed to initialize by explicit API call", inner))).isNull();
        assertThat(NativeMcpUpstreamConnector.upstreamAnswer(new java.net.ConnectException("refused"))).isNull();
    }
}
