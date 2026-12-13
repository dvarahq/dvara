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
package com.dvarahq.mcp.core.filter;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.mcp.core.extension.McpExtensionRelay;
import com.dvarahq.mcp.core.extension.McpExtensionRelays;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * An upstream's extension data reaches the caller only for an extension in use on the call. The rest is
 * removed from the result and its items, and recorded as {@code MCP_EXTENSION_UNDECLARED} with the reason.
 */
class McpExtensionRelayFilterTest {

    private static final String CHARTS = "com.example/charts";
    private static final String CHARTS_KEY = "com.example/charts";
    private static final String UNKNOWN = "io.modelcontextprotocol/related-task";

    private AuditWriter audit;
    private McpExtensionRelayFilter filter;

    @BeforeEach
    void setUp() {
        audit = mock(AuditWriter.class);
        filter = new McpExtensionRelayFilter(new McpExtensionRelays(List.of(
                new McpExtensionRelay(CHARTS, Set.of(CHARTS_KEY), Set.of()))), audit,
                Clock.fixed(Instant.parse("2026-10-07T10:00:00Z"), ZoneOffset.UTC));
    }

    private static Map<String, Object> resultWithMeta(Map<String, Object> meta) {
        return Map.of("content", List.of(Map.of("type", "text", "text", "hi")), "_meta", meta);
    }

    private McpResponse run(McpRequest request, Map<String, Object> body) {
        return filter.filter(request, r -> McpResponse.builder().httpStatus(200).body(body).build());
    }

    private static McpRequest call(Set<String> negotiated, Map<String, Object> upstream) {
        return McpRequest.builder().workspaceId("ws-1").serverId("stub").operation("tools/call").toolName("echo")
                .traceId("trace-1").negotiatedExtensions(negotiated).upstreamExtensions(upstream).build();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> meta(McpResponse response) {
        return response.getBody().get("_meta") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @Test
    void dataOfANegotiatedExtensionIsRelayed() {
        McpResponse response = run(call(Set.of(CHARTS), Map.of(CHARTS, Map.of())),
                resultWithMeta(Map.of(CHARTS_KEY, Map.of("chart", "bar"))));

        assertThat(meta(response)).containsEntry(CHARTS_KEY, Map.of("chart", "bar"));
        verify(audit, never()).write(any());
    }

    /** The server declares it, but it was not in use on this call. */
    @Test
    void dataOfAnExtensionNotNegotiatedIsRemovedAndRecorded() {
        McpResponse response = run(call(Set.of(), Map.of(CHARTS, Map.of())),
                resultWithMeta(Map.of(CHARTS_KEY, Map.of("chart", "bar"))));

        assertThat(response.getBody()).doesNotContainKey("_meta");
        assertThat(response.getBody()).containsKey("content");
        AuditEvent event = recorded();
        assertThat(event.payload()).containsEntry("reason", McpExtensionRelayFilter.NOT_NEGOTIATED)
                .containsEntry("extension_id", CHARTS).containsEntry("meta_key", CHARTS_KEY)
                .containsEntry("server_id", "stub").containsEntry("tool_name", "echo")
                .containsEntry("upstream_extensions", List.of(CHARTS)).containsEntry("trace_id", "trace-1");
        assertThat(event.workspaceId()).isEqualTo("ws-1");
    }

    /** 3a: the server never declared the extension it sends data for. */
    @Test
    void dataOfAnExtensionTheServerNeverDeclaredIsRemovedAsUndeclared() {
        run(call(null, Map.of()), resultWithMeta(Map.of(CHARTS_KEY, "x")));

        assertThat(recorded().payload()).containsEntry("reason", McpExtensionRelayFilter.UNDECLARED_BY_SERVER);
    }

    @Test
    void anOfficialKeyOfNoRelayedExtensionIsRemovedAndCoreAndVendorKeysStay() {
        Map<String, Object> meta = new java.util.LinkedHashMap<>();
        meta.put(UNKNOWN, Map.of("taskId", "t-1"));
        meta.put("io.modelcontextprotocol/subscriptionId", "s-1");
        meta.put("traceparent", "00-abc-def-01");
        meta.put("com.vendor/note", "kept");

        McpResponse response = run(call(Set.of(), null), resultWithMeta(meta));

        assertThat(meta(response)).containsOnlyKeys("io.modelcontextprotocol/subscriptionId", "traceparent",
                "com.vendor/note");
        assertThat(recorded().payload()).containsEntry("reason", McpExtensionRelayFilter.UNKNOWN_EXTENSION)
                .containsEntry("meta_key", UNKNOWN).doesNotContainKey("extension_id");
    }

    @Test
    void itemsCarryingExtensionDataAreFilteredToo() {
        Map<String, Object> body = Map.of(
                "content", List.of(
                        Map.of("type", "text", "text", "a", "_meta", Map.of(CHARTS_KEY, 1, "com.vendor/x", 2)),
                        Map.of("type", "resource", "resource", Map.of("uri", "u", "_meta", Map.of(UNKNOWN, 3)))),
                "structuredContent", Map.of("_meta", Map.of(UNKNOWN, "the tool's own data")));

        McpResponse response = run(call(Set.of(), Map.of(CHARTS, Map.of())), body);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> content = (List<Map<String, Object>>) response.getBody().get("content");
        assertThat(content.get(0).get("_meta")).isEqualTo(Map.of("com.vendor/x", 2));
        assertThat((Map<?, ?>) content.get(1).get("resource")).isEqualTo(Map.of("uri", "u"));
        // structuredContent is the tool's result, not protocol metadata: never touched.
        assertThat(response.getBody().get("structuredContent")).isEqualTo(Map.of("_meta", Map.of(UNKNOWN,
                "the tool's own data")));
    }

    /** A completed task's tool result, inside the polled task, is checked as a result is. */
    @Test
    @SuppressWarnings("unchecked")
    void aPolledTasksOwnResultIsCheckedToo() {
        McpRequest poll = McpRequest.builder().workspaceId("ws-1").serverId("stub").operation("tasks/get")
                .negotiatedExtensions(Set.of()).build();
        Map<String, Object> body = Map.of("resultType", "complete", "taskId", "t", "status", "completed",
                "result", resultWithMeta(Map.of(UNKNOWN, 1, "com.vendor/x", 2)));

        McpResponse response = run(poll, body);

        Map<String, Object> inner = (Map<String, Object>) response.getBody().get("result");
        assertThat(inner.get("_meta")).isEqualTo(Map.of("com.vendor/x", 2));
        assertThat(recorded().payload()).containsEntry("reason", McpExtensionRelayFilter.UNKNOWN_EXTENSION)
                .containsEntry("operation", "tasks/get");
    }

    @Test
    void aResultWithNothingToRemoveIsReturnedAsItCame() {
        Map<String, Object> body = resultWithMeta(Map.of("com.vendor/x", 1));

        assertThat(run(call(Set.of(), null), body).getBody()).isSameAs(body);
    }

    @Test
    void anErrorIsNotTouched() {
        McpResponse error = McpResponse.builder().httpStatus(502).errorCode("mcp_upstream_error")
                .body(Map.of("_meta", Map.of(UNKNOWN, 1))).build();

        assertThat(filter.filter(call(Set.of(), null), r -> error).getBody()).containsKey("_meta");
    }

    @Test
    void eachRemovalIsRecordedAtMostOnceADay() {
        run(call(Set.of(), null), resultWithMeta(Map.of(UNKNOWN, 1)));
        run(call(Set.of(), null), resultWithMeta(Map.of(UNKNOWN, 1)));

        verify(audit, times(1)).write(any());
    }

    private AuditEvent recorded() {
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo(McpExtensionRelayFilter.UNDECLARED_EVENT);
        return event.getValue();
    }
}
