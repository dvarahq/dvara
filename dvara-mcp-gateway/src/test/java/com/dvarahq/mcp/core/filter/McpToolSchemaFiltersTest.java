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
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.mcp.core.schema.McpToolSchemaProperties;
import com.dvarahq.mcp.core.schema.McpToolSchemaValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** Tool arguments and results against the tool's declared schemas. */
class McpToolSchemaFiltersTest {

    private static final Map<String, Object> INPUT = Map.of("type", "object",
            "properties", Map.of("email", Map.of("type", "string", "pattern", "^[^@]+@[^@]+$"),
                    "count", Map.of("type", "integer", "minimum", 1)),
            "required", List.of("email"),
            "additionalProperties", false);
    private static final Map<String, Object> OUTPUT = Map.of("type", "object",
            "properties", Map.of("temperature", Map.of("type", "number")),
            "required", List.of("temperature"));

    private final McpToolSchemaValidator validator = new McpToolSchemaValidator();
    private McpToolSchemaProperties properties;
    private AuditWriter audit;
    private final AtomicReference<McpRequest> reached = new AtomicReference<>();
    private McpResponse upstream;
    private final McpFilterChain chain = req -> {
        reached.set(req);
        return upstream;
    };

    @BeforeEach
    void setUp() {
        properties = new McpToolSchemaProperties();
        audit = mock(AuditWriter.class);
        upstream = McpResponse.builder().httpStatus(200)
                .body(Map.of("content", List.of(Map.of("type", "text", "text", "ok")),
                        "structuredContent", Map.of("temperature", 21.5)))
                .build();
    }

    private McpToolInputSchemaFilter input() {
        return new McpToolInputSchemaFilter(validator, properties, audit);
    }

    private McpToolOutputSchemaFilter output() {
        return new McpToolOutputSchemaFilter(validator, properties, audit);
    }

    private static McpRequest call(Object arguments) {
        return call(arguments, INPUT, OUTPUT, McpTransport.STREAMABLE_HTTP);
    }

    private static McpRequest call(Object arguments, Map<String, Object> in, Map<String, Object> out,
                                   McpTransport transport) {
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("name", "notify");
        if (arguments != null) {
            body.put("arguments", arguments);
        }
        return McpRequest.builder().serverId("srv").workspaceId("ws").operation("tools/call").toolName("notify")
                .traceId("tr").body(body)
                .resolvedServer(McpServer.builder().serverId("srv").transport(transport)
                        .toolCatalog(List.of(McpToolDefinition.builder().name("notify")
                                .inputSchema(in).outputSchema(out).build()))
                        .build())
                .build();
    }

    private AuditEvent onlyAuditEvent() {
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(events.capture());
        return events.getValue();
    }

    // ---- input ----

    @Test
    void conformingArguments_reachPolicy_markedValid() {
        McpRequest request = call(Map.of("email", "a@b.c", "count", 2));

        McpResponse response = input().filter(request, chain);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(reached.get().getArgumentsSchemaValid()).isTrue();
        verify(audit, never()).write(any());
    }

    @Test
    void nonConformingArguments_areRefused400_withEachViolation_andNeverReachTheChain() {
        McpResponse response = input().filter(call(Map.of("count", 0, "extra", true)), chain);

        assertThat(response.getHttpStatus()).isEqualTo(400);
        assertThat(response.getErrorCode()).isEqualTo(McpToolInputSchemaFilter.ARGS_INVALID);
        assertThat(response.getErrorMessage()).contains("notify");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> violations = (List<Map<String, Object>>)
                ((Map<String, Object>) response.getBody().get("error")).get("violations");
        assertThat(violations).extracting(v -> v.get("keyword"))
                .contains("required", "minimum", "additionalProperties");
        assertThat(reached.get()).isNull();
    }

    @Test
    void aRefusal_isRecordedAsAPolicyDecision_withPathsAndKeywordsButNoArgumentValues() {
        input().filter(call(Map.of("email", "not-an-email-but-secret-value")), chain);

        AuditEvent event = onlyAuditEvent();
        assertThat(event.eventType()).isEqualTo("MCP_TOOL_SCHEMA_VIOLATION");
        assertThat(event.payload())
                .containsEntry("policy_decision", "DENY")
                .containsEntry("policy_id", "mcp-tool-schema")
                .containsEntry("rule_id", "input-schema")
                .containsEntry("direction", "input")
                .containsEntry("tool_name", "notify")
                .containsEntry("schema_dialect", "https://json-schema.org/draft/2020-12/schema");
        assertThat(event.payload().toString()).doesNotContain("secret-value");
    }

    @Test
    void inFlagMode_theCallProceeds_markedInvalid_andIsRecordedAsFlag() {
        properties.setInputAction(McpToolSchemaProperties.Action.FLAG);

        McpResponse response = input().filter(call(Map.of("count", 0)), chain);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(reached.get().getArgumentsSchemaValid()).isFalse();
        assertThat(onlyAuditEvent().payload()).containsEntry("policy_decision", "FLAG");
    }

    @Test
    void missingArguments_areValidatedAsNone_soRequiredStillBites() {
        McpResponse response = input().filter(call(null), chain);

        assertThat(response.getErrorCode()).isEqualTo(McpToolInputSchemaFilter.ARGS_INVALID);
    }

    @Test
    void argumentsThatAreNotAnObject_areRefused() {
        assertThat(input().filter(call("a string"), chain).getErrorCode())
                .isEqualTo(McpToolInputSchemaFilter.ARGS_INVALID);
    }

    @Test
    void anUnsupportedDialect_isRefusedAsSuch_notTreatedAsPermissive() {
        McpRequest request = call(Map.of("email", "a@b.c"),
                Map.of("$schema", "https://example.com/custom", "type", "object"), null, McpTransport.STREAMABLE_HTTP);

        McpResponse response = input().filter(request, chain);

        assertThat(response.getErrorCode()).isEqualTo(McpToolInputSchemaFilter.SCHEMA_UNSUPPORTED);
        assertThat(response.getErrorMessage()).contains("not supported");
        assertThat(onlyAuditEvent().payload()).containsEntry("rule_id", "schema-unusable");
    }

    @Test
    void aRemoteRef_isNotFetched_andBlocksTheCall() {
        McpRequest request = call(Map.of("x", 1), Map.of("type", "object",
                "properties", Map.of("x", Map.of("$ref", "https://schemas.invalid/x.json"))), null,
                McpTransport.STREAMABLE_HTTP);

        assertThat(input().filter(request, chain).getErrorCode()).isEqualTo(McpToolInputSchemaFilter.SCHEMA_UNSUPPORTED);
    }

    @Test
    void aToolWithoutASchema_orNotInTheCatalog_isNotChecked() {
        McpRequest noSchema = call(Map.of("anything", 1), null, null, McpTransport.STREAMABLE_HTTP);
        assertThat(input().filter(noSchema, chain).getHttpStatus()).isEqualTo(200);
        assertThat(noSchema.getArgumentsSchemaValid()).isNull();

        McpRequest unknownTool = call(Map.of("anything", 1));
        unknownTool.setToolName("other");
        assertThat(input().filter(unknownTool, chain).getHttpStatus()).isEqualTo(200);
    }

    @Test
    void onlyToolsCallIsChecked() {
        McpRequest list = call(Map.of());
        list.setOperation("tools/list");

        assertThat(input().filter(list, chain).getHttpStatus()).isEqualTo(200);
    }

    @Test
    void aRestBridgeCallsFlatArguments_areValidated() {
        McpRequest flat = McpRequest.builder().serverId("srv").operation("tools/call").toolName("notify")
                .body(Map.of("name", "notify", "email", "a@b.c"))
                .resolvedServer(McpServer.builder().transport(McpTransport.REST_BRIDGE)
                        .toolCatalog(List.of(McpToolDefinition.builder().name("notify").inputSchema(INPUT).build()))
                        .build())
                .build();

        assertThat(input().filter(flat, chain).getHttpStatus()).isEqualTo(200);
        assertThat(flat.getArgumentsSchemaValid()).isTrue();
    }

    @Test
    void turnedOff_nothingIsChecked() {
        properties.setEnabled(false);

        assertThat(input().filter(call(Map.of("count", 0)), chain).getHttpStatus()).isEqualTo(200);
    }

    // ---- output ----

    @Test
    void aConformingStructuredResult_passes() {
        assertThat(output().filter(call(Map.of()), chain)).isSameAs(upstream);
        verify(audit, never()).write(any());
    }

    @Test
    void aNonConformingResult_isFlaggedByDefault_andReturned() {
        upstream = McpResponse.builder().httpStatus(200)
                .body(Map.of("content", List.of(), "structuredContent", Map.of("temperature", "warm")))
                .build();

        McpResponse response = output().filter(call(Map.of()), chain);

        assertThat(response).isSameAs(upstream);
        AuditEvent event = onlyAuditEvent();
        assertThat(event.payload()).containsEntry("direction", "output").containsEntry("policy_decision", "FLAG")
                .containsEntry("rule_id", "output-schema");
        assertThat(event.payload().toString()).doesNotContain("warm");
    }

    @Test
    void aNonConformingResult_inBlockMode_isA502() {
        properties.setOutputAction(McpToolSchemaProperties.Action.BLOCK);
        upstream = McpResponse.builder().httpStatus(200).latencyMs(12)
                .body(Map.of("content", List.of(), "structuredContent", Map.of())).build();

        McpResponse response = output().filter(call(Map.of()), chain);

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo(McpToolOutputSchemaFilter.OUTPUT_INVALID);
        assertThat(response.getLatencyMs()).isEqualTo(12);
        assertThat(onlyAuditEvent().payload()).containsEntry("policy_decision", "DENY");
        // The checker's sentences can quote the result, so the audit record must not keep the message.
        assertThat(response.isErrorMessageQuotesContent()).isTrue();
    }

    @Test
    void aSuccessfulResultWithoutStructuredContent_fromAToolWithAnOutputSchema_isAViolation() {
        upstream = McpResponse.builder().httpStatus(200)
                .body(Map.of("content", List.of(Map.of("type", "text", "text", "21.5")))).build();

        output().filter(call(Map.of()), chain);

        assertThat(onlyAuditEvent().payload()).containsEntry("violation_count", 1);
    }

    @Test
    void aToolError_isNotChecked() {
        upstream = McpResponse.builder().httpStatus(200)
                .body(Map.of("content", List.of(Map.of("type", "text", "text", "boom")), "isError", true)).build();

        output().filter(call(Map.of()), chain);

        verify(audit, never()).write(any());
    }

    @Test
    void theFiltersSitWhereTheIssueNeedsThem() {
        assertThat(input().order()).isGreaterThan(400).isLessThan(500);   // after registry, before policy
        assertThat(output().order()).isGreaterThan(700).isLessThan(800);  // inside routing, before PII/injection
    }
}
