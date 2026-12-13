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

import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.policy.PolicyContext;
import com.dvarahq.core.policy.PolicyDecision;
import com.dvarahq.core.policy.PolicyEngine;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.policy.McpArgRule;
import com.dvarahq.policy.dsl.McpArgRuleDsl;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An mcp_arg condition sees a live tool call's arguments. The tool-call body is {name, arguments}; the policy
 * filter used to hand the whole body to the rule, which looked the argument up at the top level, found nothing and
 * matched every call. A DENY rule then refused calls whose arguments it allows. A dry run passes the arguments map
 * itself, so it showed the rule working. Both must give the same verdict.
 */
class McpPolicyFilterArgumentsTest {

    /** DENY when {@code path} does not start with /workspace. */
    private static McpArgRule pathRule() {
        var dsl = new McpArgRuleDsl();
        dsl.setName("path");
        dsl.setPattern("^/workspace/.*");
        return McpArgRule.fromDsl(List.of(dsl));
    }

    /** A policy engine with the one rule: a match is a DENY. */
    private static PolicyEngine engineWith(McpArgRule rule) {
        PolicyEngine engine = Mockito.mock(PolicyEngine.class);
        Mockito.when(engine.evaluate(Mockito.any(PolicyContext.class), Mockito.any(ChatRequest.class)))
                .thenAnswer(inv -> rule.matches(inv.getArgument(0), inv.getArgument(1))
                        ? PolicyDecision.deny("path outside /workspace", "p1", "r1")
                        : PolicyDecision.ALLOW);
        return engine;
    }

    private static int liveStatus(String path) {
        McpPolicyFilter filter = new McpPolicyFilter(engineWith(pathRule()),
                Mockito.mock(com.dvarahq.core.audit.AuditWriter.class), ObservationRegistry.NOOP);
        McpRequest request = McpRequest.builder()
                .serverId("filesystem")
                .workspaceId("w1")
                .operation("tools/call")
                .toolName("read_file")
                // The shape native /mcp and the REST path both build: the tool's name and its arguments.
                .body(Map.of("name", "read_file", "arguments", Map.of("path", path)))
                .traceId("t-" + path.hashCode())
                .build();
        McpResponse response = filter.filter(request,
                req -> McpResponse.builder().httpStatus(200).body(Map.of("ok", true)).build());
        return response.getHttpStatus();
    }

    /** The shape the control plane policy dry run evaluates: metadata mcp.args is the arguments map. */
    private static boolean dryRunDenies(String path) {
        PolicyContext context = new PolicyContext("w1", null, null,
                Map.of("mcp.server_id", "filesystem", "mcp.tool_name", "read_file"));
        ChatRequest request = ChatRequest.builder()
                .metadata(Map.of("mcp.server_id", "filesystem", "mcp.tool_name", "read_file",
                        "mcp.args", Map.of("path", path)))
                .build();
        return !engineWith(pathRule()).evaluate(context, request).allowed();
    }

    @Test
    void anArgumentTheRuleAllowsIsNotRefused() {
        assertThat(liveStatus("/workspace/a")).isEqualTo(200);
    }

    @Test
    void anArgumentTheRuleForbidsIsRefused() {
        assertThat(liveStatus("/etc/passwd")).isEqualTo(403);
    }

    @Test
    void liveTrafficAndDryRunGiveTheSameVerdict() {
        for (String path : List.of("/workspace/a", "/etc/passwd")) {
            boolean liveDenied = liveStatus(path) == 403;
            assertThat(liveDenied).as("live vs dry run for %s", path).isEqualTo(dryRunDenies(path));
        }
    }

    @Test
    void aCallWithNoSuchArgumentIsStillTreatedAsMissing() {
        McpPolicyFilter filter = new McpPolicyFilter(engineWith(pathRule()),
                Mockito.mock(com.dvarahq.core.audit.AuditWriter.class), ObservationRegistry.NOOP);
        McpRequest request = McpRequest.builder()
                .serverId("filesystem").workspaceId("w1").operation("tools/call").toolName("read_file")
                .body(Map.of("name", "read_file", "arguments", Map.of("mode", "r")))
                .traceId("t-missing")
                .build();
        assertThat(filter.filter(request, req -> McpResponse.builder().httpStatus(200).build()).getHttpStatus())
                .isEqualTo(403);
    }
}
