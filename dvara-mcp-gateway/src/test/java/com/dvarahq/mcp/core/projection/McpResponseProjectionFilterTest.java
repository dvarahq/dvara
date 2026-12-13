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
package com.dvarahq.mcp.core.projection;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.core.workspace.WorkspaceStatus;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.mcp.core.filter.McpAuditPreFilter;
import com.dvarahq.mcp.core.filter.McpAuditResultFilter;
import com.dvarahq.mcp.core.schema.McpToolSchemaValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A tool result keeps only the fields the workspace lists for the tool. */
class McpResponseProjectionFilterTest {

    /** The over-privileged tool of the issue: the agent needed the email. */
    private static final Map<String, Object> CUSTOMER = Map.of(
            "id", "c-1",
            "email", "ada@example.com",
            "dateOfBirth", "1815-12-10",
            "payment", Map.of("card", "4111111111111111", "expiry", "12/30"),
            "orders", List.of(Map.of("id", "o-1", "total", 12, "notes", "leave at door"),
                    Map.of("id", "o-2", "total", 7, "notes", "gift")),
            "riskFlags", List.of("chargeback"));

    private static final Map<String, Object> OUTPUT_SCHEMA = Map.of("type", "object",
            "properties", Map.of("id", Map.of("type", "string"), "email", Map.of("type", "string"),
                    "dateOfBirth", Map.of("type", "string"), "payment", Map.of("type", "object"),
                    "orders", Map.of("type", "array", "items", Map.of("type", "object",
                            "properties", Map.of("id", Map.of("type", "string"), "total", Map.of("type", "number"),
                                    "notes", Map.of("type", "string")),
                            "required", List.of("id")))),
            "required", List.of("id"));

    private WorkspaceRepository workspaces;
    private McpResponse upstream;
    private final McpFilterChain chain = req -> upstream;

    @BeforeEach
    void setUp() throws Exception {
        workspaces = mock(WorkspaceRepository.class);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("content", List.of(Map.of("type", "text", "text", JsonMapper.instance().writeValueAsString(CUSTOMER))));
        body.put("structuredContent", CUSTOMER);
        upstream = McpResponse.builder().httpStatus(200).body(body).latencyMs(5).responseBytes(400).build();
    }

    private void settings(Map<String, Object> metadata) {
        when(workspaces.findById("ws")).thenReturn(Optional.of(Workspace.builder().id("ws").name("ws")
                .status(WorkspaceStatus.ACTIVE).metadata(metadata).build()));
    }

    private static McpRequest call(Map<String, Object> outputSchema) {
        McpToolDefinition tool = McpToolDefinition.builder().name("get_customer").outputSchema(outputSchema).build();
        return McpRequest.builder().serverId("crm").workspaceId("ws").operation("tools/call")
                .toolName("get_customer").traceId("tr").body(Map.of("name", "get_customer"))
                .resolvedServer(McpServer.builder().serverId("crm").transport(McpTransport.STREAMABLE_HTTP)
                        .toolCatalog(List.of(tool)).build())
                .build();
    }

    private McpResponse run(McpRequest request) {
        return new McpResponseProjectionFilter(workspaces).filter(request, chain);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> structured(McpResponse response) {
        return (Map<String, Object>) response.getBody().get("structuredContent");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> textJson(McpResponse response) throws Exception {
        Map<String, Object> block = ((List<Map<String, Object>>) response.getBody().get("content")).get(0);
        return JsonMapper.instance().readValue((String) block.get("text"), Map.class);
    }

    @Test
    void enforceKeepsOnlyTheListedFieldsInStructuredContentAndTheJsonText() throws Exception {
        settings(Map.of(McpResponseProjection.MODE_KEY, "enforce",
                McpResponseProjection.TOOLS_KEY, Map.of("crm/get_customer", List.of("email", "orders.total"))));
        McpRequest request = call(null);

        McpResponse response = run(request);

        // orders.id is not listed and there is no schema here, so it goes too.
        assertThat(structured(response)).containsOnlyKeys("email", "orders");
        assertThat(structured(response).get("orders")).isEqualTo(List.of(Map.of("total", 12), Map.of("total", 7)));
        assertThat(textJson(response)).isEqualTo(structured(response));
        assertThat(request.getResponseProjection())
                .containsEntry("mcp_response_projection", "enforce")
                // No schema, so only the listed names are known; every other key is written as *.
                .containsEntry("mcp_response_fields_stripped", List.of("*", "orders.*"))
                .containsEntry("mcp_response_fields_stripped_count", 6);
        // The upstream's own map is not changed: it may be held elsewhere.
        assertThat(upstream.getBody().get("structuredContent")).isSameAs(CUSTOMER);
        assertThat(response.getLatencyMs()).isEqualTo(5);
        assertThat(response.getResponseBytes()).isEqualTo(400);
    }

    @Test
    void aFieldTheOutputSchemaRequiresIsKeptSoTheResultStaysValid() {
        settings(Map.of(McpResponseProjection.MODE_KEY, "enforce",
                McpResponseProjection.TOOLS_KEY, Map.of("crm/get_customer", "email, orders.total")));
        McpRequest request = call(OUTPUT_SCHEMA);

        McpResponse response = run(request);

        assertThat(structured(response)).containsOnlyKeys("id", "email", "orders");
        assertThat(structured(response).get("orders"))
                .isEqualTo(List.of(Map.of("id", "o-1", "total", 12), Map.of("id", "o-2", "total", 7)));
        assertThat(request.getResponseProjection())
                .containsEntry("mcp_response_fields_kept_required", List.of("id", "orders.id"));
        McpToolSchemaValidator.Outcome outcome = new McpToolSchemaValidator()
                .validate(OUTPUT_SCHEMA, structured(response));
        assertThat(outcome.status()).isEqualTo(McpToolSchemaValidator.Status.VALID);
    }

    @Test
    void fieldsTheOutputSchemaDoesNotDeclareAreRecordedAsASignal() {
        settings(Map.of(McpResponseProjection.MODE_KEY, "discover"));
        McpRequest request = call(OUTPUT_SCHEMA);

        run(request);

        // riskFlags is not in the schema and not in a keep-list: it could be data, so it is written as *.
        assertThat(request.getResponseProjection())
                .containsEntry("mcp_response_undeclared_fields", List.of("*"))
                .containsEntry("mcp_response_undeclared_fields_count", 1);
    }

    @Test
    void anUndeclaredFieldTheKeepListNamesIsRecordedByName() {
        settings(Map.of(McpResponseProjection.MODE_KEY, "discover",
                McpResponseProjection.TOOLS_KEY, Map.of("crm/get_customer", List.of("email", "riskFlags"))));
        McpRequest request = call(OUTPUT_SCHEMA);

        run(request);

        assertThat(request.getResponseProjection())
                .containsEntry("mcp_response_undeclared_fields", List.of("riskFlags"));
    }

    /** A map keyed by data: the keys are email addresses and account numbers, not field names. */
    private static final Map<String, Object> BY_EMAIL = Map.of("customers", Map.of(
            "alice@example.com", Map.of("email", "alice@example.com", "tier", "gold", "ssn", "078-05-1120"),
            "bob@example.com", Map.of("email", "bob@example.com", "tier", "silver", "ssn", "219-09-9999")),
            "accounts", Map.of("GB82WEST12345698765432", 120));

    private void byEmail() {
        upstream = McpResponse.builder().httpStatus(200)
                .body(new LinkedHashMap<>(Map.of("structuredContent", BY_EMAIL))).build();
    }

    @Test
    void discoverWritesADataValuedKeyAsAStarNeverAsTheKey() {
        settings(Map.of(McpResponseProjection.MODE_KEY, "discover"));
        byEmail();
        McpRequest request = call(null);

        run(request);

        Map<String, Object> record = request.getResponseProjection();
        assertThat(record)
                .containsEntry("mcp_response_fields", List.of("*", "*.*", "*.*.*"))
                .containsEntry("mcp_response_fields_count", 11);
        assertThat(record.toString()).doesNotContain("example.com", "GB82WEST", "customers");
    }

    @Test
    void theOutputSchemaNamesTheFieldsAndAnAdditionalPropertiesKeyIsAStar() {
        Map<String, Object> customer = Map.of("type", "object", "properties",
                Map.of("email", Map.of("type", "string"), "tier", Map.of("type", "string")));
        Map<String, Object> schema = Map.of("type", "object", "properties", Map.of(
                "customers", Map.of("type", "object", "additionalProperties", customer),
                "accounts", Map.of("type", "object", "patternProperties", Map.of("^[A-Z0-9]+$",
                        Map.of("type", "number")))));
        settings(Map.of(McpResponseProjection.MODE_KEY, "discover",
                McpResponseProjection.TOOLS_KEY, Map.of("crm/get_customer", List.of("customers.*.email"))));
        byEmail();
        McpRequest request = call(schema);

        run(request);

        Map<String, Object> record = request.getResponseProjection();
        assertThat(record)
                // ssn is named by neither, so its key is a star too.
                .containsEntry("mcp_response_fields", List.of("accounts", "accounts.*", "customers",
                        "customers.*", "customers.*.*", "customers.*.email", "customers.*.tier"))
                .containsEntry("mcp_response_fields_count", 11)
                .containsEntry("mcp_response_fields_would_strip", List.of("accounts", "customers.*.*",
                        "customers.*.tier"))
                .containsEntry("mcp_response_fields_would_strip_count", 5);
        assertThat(record.toString()).doesNotContain("example.com", "GB82WEST");
    }

    @Test
    void aStarInTheKeepListKeepsTheFieldUnderEveryKey() {
        settings(Map.of(McpResponseProjection.MODE_KEY, "enforce",
                McpResponseProjection.TOOLS_KEY, Map.of("crm/get_customer", List.of("customers.*.email"))));
        byEmail();
        McpRequest request = call(null);

        McpResponse response = run(request);

        assertThat(structured(response)).isEqualTo(Map.of("customers", Map.of(
                "alice@example.com", Map.of("email", "alice@example.com"),
                "bob@example.com", Map.of("email", "bob@example.com"))));
        assertThat(request.getResponseProjection())
                .containsEntry("mcp_response_fields_stripped", List.of("*", "customers.*.*"))
                .containsEntry("mcp_response_fields_stripped_count", 5);
        assertThat(request.getResponseProjection().toString()).doesNotContain("example.com");
    }

    @Test
    void discoverRecordsTheShapeAndWhatEnforceWouldRemoveAndChangesNothing() {
        settings(Map.of(McpResponseProjection.MODE_KEY, "discover",
                McpResponseProjection.TOOLS_KEY, Map.of("crm/get_customer", List.of("email"))));
        McpRequest request = call(null);

        McpResponse response = run(request);

        assertThat(response).isSameAs(upstream);
        assertThat(request.getResponseProjection())
                .containsEntry("mcp_response_projection", "discover")
                .containsEntry("mcp_response_fields", List.of("*", "*.*", "email"))
                .containsEntry("mcp_response_fields_count", 11)
                .containsEntry("mcp_response_fields_would_strip_count", 5)
                .doesNotContainKey("mcp_response_fields_stripped");
    }

    @Test
    void withNothingSetEveryResultIsUnchangedAndNothingIsRecorded() {
        settings(Map.of());
        McpRequest request = call(null);

        assertThat(run(request)).isSameAs(upstream);
        assertThat(request.getResponseProjection()).isNull();
    }

    @Test
    void aToolWithNoEntryIsLeftAloneEvenUnderEnforce() {
        settings(Map.of(McpResponseProjection.MODE_KEY, "enforce",
                McpResponseProjection.TOOLS_KEY, Map.of("crm/other_tool", List.of("email"))));
        McpRequest request = call(null);

        assertThat(run(request)).isSameAs(upstream);
        assertThat(request.getResponseProjection()).doesNotContainKey("mcp_response_fields_stripped");
    }

    @Test
    void aToolErrorIsNotProjected() {
        settings(Map.of(McpResponseProjection.MODE_KEY, "enforce",
                McpResponseProjection.TOOLS_KEY, Map.of("crm/get_customer", List.of("email"))));
        upstream = McpResponse.builder().httpStatus(200).body(Map.of("isError", true,
                "content", List.of(Map.of("type", "text", "text", "{\"error\":\"no such customer\"}")))).build();
        McpRequest request = call(null);

        assertThat(run(request)).isSameAs(upstream);
        assertThat(request.getResponseProjection()).isNull();
    }

    @Test
    void aTextBlockThatIsNotJsonIsLeftAndCounted() {
        settings(Map.of(McpResponseProjection.MODE_KEY, "enforce",
                McpResponseProjection.TOOLS_KEY, Map.of("crm/get_customer", List.of("email"))));
        upstream = McpResponse.builder().httpStatus(200).body(Map.of(
                "content", List.of(Map.of("type", "text", "text", "Ada, born 1815")),
                "structuredContent", CUSTOMER)).build();
        McpRequest request = call(null);

        McpResponse response = run(request);

        assertThat(structured(response)).containsOnlyKeys("email");
        assertThat(response.getBody().get("content"))
                .isEqualTo(List.of(Map.of("type", "text", "text", "Ada, born 1815")));
        assertThat(request.getResponseProjection()).containsEntry("mcp_response_text_blocks_unprojected", 1);
    }

    @Test
    void aRestServersOwnJsonIsProjectedWhole() {
        settings(Map.of(McpResponseProjection.MODE_KEY, "enforce",
                McpResponseProjection.TOOLS_KEY, Map.of("crm/get_customer", List.of("email"))));
        upstream = McpResponse.builder().httpStatus(200).body(new LinkedHashMap<>(CUSTOMER)).build();
        McpRequest request = call(null);

        assertThat(run(request).getBody()).isEqualTo(Map.of("email", "ada@example.com"));
    }

    @Test
    void anUnknownModeRecordsButRemovesNothing() {
        settings(Map.of(McpResponseProjection.MODE_KEY, "enforec",
                McpResponseProjection.TOOLS_KEY, Map.of("crm/get_customer", List.of("email"))));
        McpRequest request = call(null);

        assertThat(run(request)).isSameAs(upstream);
        assertThat(request.getResponseProjection()).containsEntry("mcp_response_projection", "discover");
    }

    @Test
    void theToolResultRecordCarriesTheNamesOfRemovedFieldsAndNoValue() {
        settings(Map.of(McpResponseProjection.MODE_KEY, "enforce",
                McpResponseProjection.TOOLS_KEY, Map.of("crm/get_customer", List.of("email"))));
        AuditWriter audit = mock(AuditWriter.class);
        McpAuditPreFilter auditFilter = new McpAuditPreFilter(audit);
        McpResponseProjectionFilter projection = new McpResponseProjectionFilter(workspaces);
        McpRequest request = call(null);
        // The chain in its real order: result record (590), audit (700), projection (780), upstream.
        McpFilterChain afterAudit = req -> projection.filter(req, chain);
        McpFilterChain afterResult = req -> auditFilter.filter(req, afterAudit);

        new McpAuditResultFilter().filter(request, afterResult);

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeastOnce()).write(events.capture());
        AuditEvent result = events.getAllValues().stream()
                .filter(e -> "MCP_TOOL_RESULT".equals(e.eventType())).findFirst().orElseThrow();
        assertThat(result.payload())
                .containsEntry("mcp_response_projection", "enforce")
                .containsEntry("mcp_response_fields_stripped", List.of("*"))
                .containsEntry("mcp_response_fields_stripped_count", 5);
        assertThat(result.payload().toString()).doesNotContain("4111111111111111", "1815-12-10", "chargeback");
    }

    @Test
    void itSitsBetweenTheOutputSchemaCheckAndTheScans() {
        assertThat(new McpResponseProjectionFilter(workspaces).order()).isGreaterThan(650).isLessThan(790);
    }
}
