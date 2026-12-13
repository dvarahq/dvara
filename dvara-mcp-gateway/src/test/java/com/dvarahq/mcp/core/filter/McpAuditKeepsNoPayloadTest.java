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
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.core.workspace.WorkspaceStatus;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpToolCallRecord;
import com.dvarahq.gateway.core.mcp.McpToolCallRepository;
import com.dvarahq.gateway.core.mcp.PendingApproval;
import com.dvarahq.mcp.core.projection.McpResponseProjection;
import com.dvarahq.mcp.core.projection.McpResponseProjectionFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The MCP plane keeps no tool payload. The audit events and the {@code mcp_tool_calls} row of a call hold
 * facts about the call (names, a hash of the arguments, sizes, booleans, codes), never the argument values or the
 * result. See {@code docs/adr/MCP-AUDIT-KEEPS-NO-PAYLOAD.md}.
 *
 * <p>Two guards. The first sends a call whose arguments and result carry marker strings and checks that no
 * marker reaches anything written. The second fixes the fields of the two MCP records that are stored: a new
 * field fails here, so whoever adds it has to decide, and write down, that it holds no payload.</p>
 */
class McpAuditKeepsNoPayloadTest {

    private static final String ARGUMENT_MARKER = "ARG-MARKER-5b1e0c";
    private static final String RESULT_MARKER = "RESULT-MARKER-c7d2a9";
    /** A value a server used as a map key. */
    private static final String KEY_MARKER = "KEY-MARKER-3485";

    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    @Test
    void noArgumentValueOrResultContentReachesTheAuditEventsOrTheToolCallRow() throws Exception {
        AuditWriter auditWriter = mock(AuditWriter.class);
        McpToolCallRepository repository = mock(McpToolCallRepository.class);
        McpAuditPreFilter filter = new McpAuditPreFilter(auditWriter, repository);

        McpRequest request = McpRequest.builder()
                .serverId("crm").operation("tools/call").toolName("lookup_customer")
                .traceId("trace-1700").workspaceId("ws-1700").sessionId("session-1700").userId("user-1700")
                .body(Map.of("name", "lookup_customer",
                        "arguments", Map.of("customer_ssn", ARGUMENT_MARKER, "note", "call " + ARGUMENT_MARKER)))
                .build();
        McpFilterChain upstream = req -> McpResponse.builder()
                .httpStatus(200)
                .body(Map.of("result", Map.of("content",
                        List.of(Map.of("type", "text", "text", "customer record " + RESULT_MARKER)))))
                .latencyMs(12).responseBytes(64)
                .build();

        McpAuditPreFilter.recordingFinalOutcome(request, req -> filter.filter(req, upstream));

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, atLeastOnce()).write(events.capture());
        ArgumentCaptor<McpToolCallRecord> rows = ArgumentCaptor.forClass(McpToolCallRecord.class);
        verify(repository).save(rows.capture());

        List<String> written = new ArrayList<>();
        for (AuditEvent event : events.getAllValues()) {
            written.add(event.eventType() + " " + JSON.writeValueAsString(event.payload()));
        }
        written.add("mcp_tool_calls " + JSON.writeValueAsString(rows.getValue()));

        assertThat(events.getAllValues()).extracting(AuditEvent::eventType)
                .contains("MCP_TOOL_INTENT", "MCP_TOOL_RESULT");
        assertThat(written).allSatisfy(text -> assertThat(text)
                .as("an MCP audit record must hold no argument value or result content")
                .doesNotContain(ARGUMENT_MARKER)
                .doesNotContain(RESULT_MARKER));
        // What the record keeps instead: a hash of the arguments and the size of the result.
        assertThat(events.getAllValues().get(0).payload()).containsKey("args_hash");
        assertThat(rows.getValue().getResponseBytes()).isEqualTo(64);
    }

    @Test
    void aValueAServerUsedAsAMapKeyDoesNotReachTheRecordAsAFieldPath() {
        // Response projection records field paths, and a result keyed by data makes the key part of a path.
        WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
        for (String mode : List.of("discover", "enforce")) {
            AuditWriter auditWriter = mock(AuditWriter.class);
            when(workspaces.findById("ws-1700")).thenReturn(Optional.of(Workspace.builder().id("ws-1700").name("w")
                    .status(WorkspaceStatus.ACTIVE).metadata(Map.of(McpResponseProjection.MODE_KEY, mode,
                            McpResponseProjection.TOOLS_KEY, Map.of("crm/lookup_customer", "customers.*.tier")))
                    .build()));
            McpAuditPreFilter audit = new McpAuditPreFilter(auditWriter);
            McpResponseProjectionFilter projection = new McpResponseProjectionFilter(workspaces);
            McpRequest request = McpRequest.builder().serverId("crm").operation("tools/call")
                    .toolName("lookup_customer").traceId("trace-3485-" + mode).workspaceId("ws-1700").build();
            McpFilterChain server = req -> McpResponse.builder().httpStatus(200)
                    .body(Map.of("structuredContent", Map.of("customers", Map.of(
                            "alice." + KEY_MARKER + "@example.com", Map.of("tier", "gold", "note", RESULT_MARKER),
                            KEY_MARKER + "-id-42", Map.of("tier", "silver",
                                    KEY_MARKER + "-nested", RESULT_MARKER)))))
                    .latencyMs(3).responseBytes(90).build();

            McpAuditPreFilter.recordingFinalOutcome(request,
                    req -> audit.filter(req, r -> projection.filter(r, server)));

            ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
            verify(auditWriter, atLeastOnce()).write(events.capture());
            Map<String, Object> result = events.getAllValues().stream()
                    .filter(e -> "MCP_TOOL_RESULT".equals(e.eventType())).findFirst().orElseThrow().payload();
            assertThat(result).as(mode).containsEntry("mcp_response_projection", mode);
            assertThat(String.valueOf(result)).as(mode + ": a field path must not hold a key the server chose")
                    .doesNotContain(KEY_MARKER)
                    .doesNotContain(RESULT_MARKER)
                    .contains("customers.*.*");
        }
    }

    @Test
    void anErrorMessageThatQuotesTheCallIsWithheldFromTheRecordButReachesTheCaller() {
        AuditWriter auditWriter = mock(AuditWriter.class);
        McpAuditPreFilter filter = new McpAuditPreFilter(auditWriter);
        McpRequest request = McpRequest.builder().serverId("crm").operation("tools/call").toolName("lookup_customer")
                .traceId("trace-1700b").workspaceId("ws-1700").build();
        // A server's own error text, which echoes the argument it was given.
        McpFilterChain upstream = req -> McpResponse.builder()
                .httpStatus(400).errorCode("mcp_upstream_rejected")
                .errorMessage("The MCP server answered with an error: no customer " + ARGUMENT_MARKER)
                .errorMessageQuotesContent(true)
                .build();

        McpResponse outcome = McpAuditPreFilter.recordingFinalOutcome(request, req -> filter.filter(req, upstream));

        assertThat(outcome.getErrorMessage()).as("the caller still gets the server's message").contains(ARGUMENT_MARKER);
        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, atLeastOnce()).write(events.capture());
        Map<String, Object> result = events.getAllValues().stream()
                .filter(e -> "MCP_TOOL_RESULT".equals(e.eventType())).findFirst().orElseThrow().payload();
        assertThat(result)
                .containsEntry("error_code", "mcp_upstream_rejected")
                .containsEntry("error_message_withheld", true)
                .doesNotContainKey("error_message");
        assertThat(result.toString()).doesNotContain(ARGUMENT_MARKER);
    }

    @Test
    void aGatewayWrittenErrorMessageIsStillRecorded() {
        AuditWriter auditWriter = mock(AuditWriter.class);
        McpAuditPreFilter filter = new McpAuditPreFilter(auditWriter);
        McpRequest request = McpRequest.builder().serverId("crm").operation("tools/call").toolName("lookup_customer")
                .traceId("trace-1700c").workspaceId("ws-1700").build();
        McpFilterChain upstream = req -> McpResponse.builder()
                .httpStatus(502).errorCode("mcp_server_unavailable").errorMessage("The MCP server is unavailable")
                .build();

        filter.filter(request, upstream);

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditWriter, atLeastOnce()).write(events.capture());
        assertThat(events.getAllValues().get(events.getAllValues().size() - 1).payload())
                .containsEntry("error_message", "The MCP server is unavailable")
                .doesNotContainKey("error_message_withheld");
    }

    @Test
    void theStoredToolCallRowHasOnlyTheFieldsThatHoldNoPayload() {
        assertThat(instanceFields(McpToolCallRecord.class))
                .as("A new field on McpToolCallRecord is stored in mcp_tool_calls. It must not hold an argument value "
                        + "or result content (docs/adr/MCP-AUDIT-KEEPS-NO-PAYLOAD.md). Check, then add it here.")
                .isEqualTo(Set.of("id", "workspaceId", "sessionId", "traceId", "serverId", "toolName", "operation",
                        "userId", "policyDecision", "httpStatus", "latencyMs", "responseBytes", "isError",
                        "errorCode", "piiInArgs", "piiInResponse", "timestamp", "credentialFingerprint", "authMode",
                        // The end user and tags the caller named in a header or _meta, never the arguments.
                        "tags",
                        // How a delegated token reached the server, the exchanged token's fingerprint, and
                        // the audience and scopes asked for or granted; never a token, an argument or a result.
                        "delegationMode", "issuedTokenFingerprint", "exchangeAudience", "exchangeScopes",
                        // The server's containment, one of five fixed words; never anything from the call.
                        "containment"));
    }

    @Test
    void theStoredApprovalRequestHasOnlyTheFieldsThatHoldNoPayload() {
        assertThat(instanceFields(PendingApproval.class))
                .as("A new field on PendingApproval is stored in mcp_approvals. It must not hold an argument value "
                        + "(docs/adr/MCP-AUDIT-KEEPS-NO-PAYLOAD.md). Check, then add it here.")
                .isEqualTo(Set.of("eventId", "workspaceId", "serverId", "toolName", "sessionId", "userId",
                        "matchedRules", "requestedAt", "expiresAt",
                        // The call's environment and the id of its API key (never the key), for who decides.
                        "environmentId", "apiKeyId",
                        // A SHA-256 of the call's identity (the arguments only as their hash), the park age
                        // and two times; never an argument value.
                        "callKey", "parkMaxAgeSeconds", "parkedAt", "parkExpiresAt",
                        // A chat call a policy rule held: its kind, the model it named, the policy and rule
                        // that held it, and the request's size. Never the prompt.
                        "callKind", "model", "policyId", "ruleId", "requestBytes",
                        // The one exception, decided by the owner. The arguments, only when the workspace sets
                        // approval.show-arguments, only after the PII and secret detectors redacted them, at most
                        // 4,096 bytes. Kept on the approval row so they can be deleted; never in an audit event.
                        "argumentsPreview", "argumentsTruncated"));
    }

    private static Set<String> instanceFields(Class<?> type) {
        return Arrays.stream(type.getDeclaredFields())
                .filter(f -> !Modifier.isStatic(f.getModifiers()) && !f.isSynthetic())
                .map(Field::getName)
                .collect(Collectors.toSet());
    }
}
