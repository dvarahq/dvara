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
package com.dvarahq.mcp.core.input;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.mcp.core.chain.DefaultMcpFilterChain;
import com.dvarahq.mcp.core.filter.McpApprovalHolds;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Checks a tool in a sampling exchange the way a {@code tools/call} of that tool is checked, through the same
 * filters, so there is one set of rules and no copy of them.
 *
 * <p>A tool call a model asks for while answering a server's sampling request is run by the server, not by the
 * gateway. So the check builds the {@code tools/call} the caller would have made (the same caller, workspace,
 * session and server), marks it ({@link McpRequest#getSampledToolCheck()}) and passes it through the filters that
 * check such calls ({@link McpFilter#checksSampledToolCalls()}: the catalog and the caller's access, the argument
 * size, the input schema, command injection, policy, the PII scan of the arguments and injection detection). It
 * ends in a step of its own that sends nothing. A call a rule would hold for a person is refused: a sampling
 * exchange cannot wait for one ({@link McpApprovalHolds}).
 *
 * <p>Before the model call, each tool the server offers is checked the same way with the filters that need no
 * arguments ({@link McpFilter#checksSampledToolOffers()}): it must be a tool of that server which the caller may call.
 */
public class McpSampledToolChecks {

    /** The code of a tool call refused because a rule would hold it for a person, which sampling cannot wait for. */
    public static final String APPROVAL_REQUIRED = "MCP_SAMPLING_TOOL_APPROVAL_REQUIRED";

    private final Supplier<List<McpFilter>> filters;
    private final McpApprovalHolds holds;

    /**
     * @param filters the gateway's MCP filters, read at each check (the list holds the filter that asks)
     * @param holds   the rules that would hold a call for a person; null holds nothing
     */
    public McpSampledToolChecks(Supplier<List<McpFilter>> filters, McpApprovalHolds holds) {
        this.filters = filters;
        this.holds = holds;
    }

    /**
     * The outcome of one check.
     *
     * @param refusal   null when allowed; otherwise the refusal a {@code tools/call} would have got
     * @param arguments the arguments after the checks, which may have rewritten them (a PII redaction)
     */
    public record Checked(McpResponse refusal, Map<String, Object> arguments) {

        public boolean allowed() {
            return refusal == null;
        }

        /** The refusal's code, or null when allowed. */
        public String code() {
            return refusal == null ? null : refusal.getErrorCode();
        }
    }

    /** Whether the server's offered tool is one the caller may call. */
    public Checked offer(McpRequest caller, String toolName) {
        return run(caller, McpRequest.SAMPLED_TOOL_OFFER, toolName, Map.of(), McpFilter::checksSampledToolOffers);
    }

    /** Whether the model's tool call passes every check a {@code tools/call} of that tool gets. */
    public Checked call(McpRequest caller, String toolName, Map<String, Object> arguments) {
        return run(caller, McpRequest.SAMPLED_TOOL_CALL, toolName, arguments, McpFilter::checksSampledToolCalls);
    }

    private Checked run(McpRequest caller, String kind, String toolName, Map<String, Object> arguments,
                        Predicate<McpFilter> takesPart) {
        McpRequest check = checkRequest(caller, kind, toolName, arguments);
        AtomicReference<Map<String, Object>> passed = new AtomicReference<>();
        List<McpFilter> chain = new ArrayList<>();
        for (McpFilter filter : filters.get()) {
            if (takesPart.test(filter)) {
                chain.add(filter);
            }
        }
        chain.sort(Comparator.comparingInt(McpFilter::order));
        chain.add(new McpFilter() {
            @Override
            public McpResponse filter(McpRequest request, McpFilterChain next) {
                passed.set(request.getBody());
                return McpResponse.builder().httpStatus(200).body(Map.of()).build();
            }

            @Override
            public int order() {
                return Integer.MAX_VALUE;
            }
        });
        McpResponse response;
        try {
            response = new DefaultMcpFilterChain(chain).doFilter(check);
        } catch (GatewayException e) {
            return new Checked(refusal(403, e.getCode(), e.getMessage()), null);
        }
        if (passed.get() == null || response == null || response.getHttpStatus() >= 400
                || response.getErrorCode() != null) {
            return new Checked(response != null ? response
                    : refusal(403, "MCP_SAMPLING_TOOL_REFUSED", "The tool call was refused."), null);
        }
        if (McpRequest.SAMPLED_TOOL_CALL.equals(kind) && holds != null) {
            Set<String> held = holds.of(check);
            if (!held.isEmpty()) {
                return new Checked(refusal(403, APPROVAL_REQUIRED, "The tool call '" + toolName
                        + "' needs a person's approval (" + held + "), which a model call made for an MCP server "
                        + "cannot wait for."), null);
            }
        }
        Map<String, Object> body = passed.get();
        @SuppressWarnings("unchecked")
        Map<String, Object> checkedArguments = body.get("arguments") instanceof Map<?, ?> a
                ? (Map<String, Object>) a : arguments;
        return new Checked(null, checkedArguments);
    }

    /**
     * The {@code tools/call} the caller would have made: its identity, workspace, session and server, with nothing
     * carried over that belongs to the call it is answering (its server state, holds, task and listeners).
     */
    static McpRequest checkRequest(McpRequest caller, String kind, String toolName, Map<String, Object> arguments) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", toolName);
        body.put("arguments", arguments != null ? new LinkedHashMap<>(arguments) : new LinkedHashMap<>());
        return caller.toBuilder()
                .operation("tools/call")
                .toolName(toolName)
                .body(body)
                .sampledToolCheck(kind)
                .resolvedServer(null)
                .resolvedCredential(null)
                .delegatedToken(null)
                .policyDecision(null)
                .argumentsSchemaValid(null)
                .piiAction(null)
                .budgetResult(null)
                .approvalHoldListener(null)
                .progressListener(null)
                .progressMessageScreen(null)
                .inputRequestsRelayable(false)
                .samplingByGateway(false)
                .samplingToolsByGateway(false)
                .taskHandle(null)
                .taskOwner(null)
                .taskRef(null)
                .taskApproval(null)
                .taskToolName(null)
                .taskApprovalChecked(false)
                .responseProjection(null)
                .provenanceHold(null)
                .samplingAnswered(false)
                .sessionRiskHold(null)
                .policyHold(null)
                .build();
    }

    private static McpResponse refusal(int status, String code, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("message", message);
        error.put("type", "mcp_error");
        error.put("code", code == null ? "mcp_sampling_tool_refused" : code.toLowerCase(java.util.Locale.ROOT));
        return McpResponse.builder().httpStatus(status).errorCode(code).errorMessage(message)
                .body(Map.of("error", error)).latencyMs(0).responseBytes(0).build();
    }
}
