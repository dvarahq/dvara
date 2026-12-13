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

import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.mcp.core.extension.McpExtensionRelays;
import com.dvarahq.mcp.core.tasks.McpTasks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The native connector carries the MCP Tasks extension to a 2026-07-28 server that declares it: a task the
 * call negotiated is accepted with its {@code ttlMs}, the task methods are sent with the server's task id in
 * {@code Mcp-Name}, and a task the call did not negotiate, or on a request the extension does not augment, is refused.
 * Each test runs against a real HTTP server ({@link StatelessStubServer}).
 */
class NativeMcpUpstreamTasksTest {

    private static final com.dvarahq.gateway.core.net.RegisteredUpstreamEgress LOOPBACK =
            com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.loopbackAllowedForTests();
    private static final Map<String, Object> TASKS = Map.of(McpTasks.EXTENSION_ID, Map.of());

    private final NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector(null, LOOPBACK);
    private StatelessStubServer upstream;

    @BeforeEach
    void start() throws Exception {
        upstream = new StatelessStubServer(List.of("2026-07-28"));
        upstream.extensions = TASKS;
        connector.setRelays(new McpExtensionRelays(List.of(McpTasks.RELAY)));
    }

    @AfterEach
    void stop() {
        connector.evictAll();
        upstream.close();
    }

    @Test
    void aTaskTheCallNegotiatedIsAcceptedWithItsLifetime() {
        McpRequest call = request("tools/call", "slow", Map.of("name", "slow", "arguments", Map.of()), TASKS);

        McpResponse response = connector.forward(call);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(call.getNegotiatedExtensions()).containsExactly(McpTasks.EXTENSION_ID);
        assertThat(upstream.last("tools/call").meta().get("io.modelcontextprotocol/clientCapabilities"))
                .isEqualTo(Map.of("extensions", TASKS));
        assertThat(response.getBody()).containsEntry("resultType", "task").containsEntry("taskId", "up-1")
                .containsEntry("status", "working")
                // The task's lifetime, not a cache hint: it is not removed, and not kept as one.
                .containsEntry("ttlMs", 60_000);
        assertThat(response.getUpstreamTtlMs()).isNull();
    }

    /** The extension: "A server MUST NOT return CreateTaskResult to a client that did not include the extension". */
    @Test
    void aTaskTheCallDidNotNegotiateIsRefusedAndNamedForTheRecord() {
        McpRequest call = request("tools/call", "rogue", Map.of("name", "rogue", "arguments", Map.of()), null);

        McpResponse response = connector.forward(call);

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("mcp_upstream_error");
        assertThat(((Map<?, ?>) response.getBody().get("error")).get("result_type")).isEqualTo("task");
    }

    @Test
    void theTaskMethodsGoToTheServerWithItsOwnTaskIdInMcpName() {
        connector.forward(request("tools/call", "slow", Map.of("name", "slow", "arguments", Map.of()), TASKS));

        McpResponse polled = connector.forward(request(McpTasks.GET, null, Map.of("taskId", "up-1"), TASKS));
        assertThat(polled.getHttpStatus()).isEqualTo(200);
        assertThat(polled.getBody()).containsEntry("status", "input_required").containsKey("inputRequests")
                .containsEntry("ttlMs", 60_000);
        assertThat(upstream.last(McpTasks.GET).header("Mcp-Name")).isEqualTo("up-1");

        McpResponse updated = connector.forward(request(McpTasks.UPDATE, null,
                Map.of("taskId", "up-1", "inputResponses", Map.of("confirm", "yes")), TASKS));
        assertThat(updated.getHttpStatus()).isEqualTo(200);
        assertThat(upstream.last(McpTasks.UPDATE).params()).containsEntry("inputResponses", Map.of("confirm", "yes"));

        McpResponse done = connector.forward(request(McpTasks.GET, null, Map.of("taskId", "up-1"), TASKS));
        assertThat(done.getBody()).containsEntry("status", "completed").containsKey("result");

        McpResponse cancelled = connector.forward(request(McpTasks.CANCEL, null, Map.of("taskId", "up-1"), TASKS));
        assertThat(cancelled.getHttpStatus()).isEqualTo(200);
        assertThat(upstream.taskStatus).containsEntry("up-1", "cancelled");
    }

    /** A server that no longer declares the extension is not sent a task method it would refuse with -32021. */
    @Test
    void aTaskMethodIsNotSentToAServerThatNoLongerDeclaresTasks() {
        upstream.extensions = Map.of();

        McpResponse response = connector.forward(request(McpTasks.GET, null, Map.of("taskId", "up-1"), TASKS));

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("mcp_tasks_not_negotiated");
        assertThat(upstream.count(McpTasks.GET)).isZero();
    }

    /** A handshake revision has no Tasks extension to continue a task on. */
    @Test
    void aTaskMethodIsNotSentToAHandshakeServer() throws Exception {
        upstream.close();
        upstream = new StatelessStubServer(List.of("2025-11-25"));
        upstream.extensions = TASKS;

        McpResponse response = connector.forward(request(McpTasks.GET, null, Map.of("taskId", "up-1"), TASKS));

        assertThat(response.getErrorCode()).isEqualTo("mcp_tasks_not_negotiated");
        assertThat(upstream.count(McpTasks.GET)).isZero();
    }

    private McpServer server() {
        return McpServer.builder().id("row-1").serverId("stub").workspaceId("ws-1")
                .transport(McpTransport.STREAMABLE_HTTP).url(upstream.url()).endpointPath("/mcp").build();
    }

    private McpRequest request(String operation, String tool, Map<String, Object> body, Map<String, Object> granted) {
        return McpRequest.builder().workspaceId("ws-1").serverId("stub").operation(operation).toolName(tool)
                .body(new java.util.LinkedHashMap<>(body)).resolvedServer(server()).grantedExtensions(granted)
                .build();
    }
}
