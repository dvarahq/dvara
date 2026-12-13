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
package com.dvarahq.mcp.core.extension;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.policy.PolicyContext;
import com.dvarahq.core.policy.PolicyDecision;
import com.dvarahq.core.policy.PolicyEngine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A workspace policy can deny an MCP extension by name and version. The allow-list decides first; a policy
 * can only narrow what it allows. A denied extension is not granted and is recorded with the policy and rule.
 */
class McpExtensionPolicyTest {

    private static final String TASKS = "io.modelcontextprotocol/tasks";
    private static final McpExtensionGovernor.Caller CALLER = new McpExtensionGovernor.Caller(
            "workspace-1", "client", "1", "2025-06-18", "initialize", "trace-1");

    private AuditWriter audit;
    private PolicyEngine policy;
    private McpExtensionGovernor governor;

    @BeforeEach
    void setUp() {
        audit = mock(AuditWriter.class);
        policy = mock(PolicyEngine.class);
        when(policy.evaluate(any(), any())).thenReturn(PolicyDecision.ALLOW);
        governor = new McpExtensionGovernor(McpExtensionAllowList.parse("io.modelcontextprotocol/*"), null, audit,
                Set.of(TASKS), Clock.fixed(Instant.parse("2026-10-01T10:00:00Z"), ZoneOffset.UTC));
        governor.setPolicyEngine(policy);
    }

    @Test
    void theExtensionAndItsVersionAreWhatThePolicySees() {
        assertThat(governor.negotiate(Map.of(TASKS, Map.of("version", "2")), CALLER)).containsOnlyKeys(TASKS);

        var context = ArgumentCaptor.forClass(PolicyContext.class);
        var request = ArgumentCaptor.forClass(ChatRequest.class);
        verify(policy).evaluate(context.capture(), request.capture());
        assertThat(context.getValue().workspaceId()).isEqualTo("workspace-1");
        assertThat(context.getValue().attributes())
                .containsEntry("mcp.operation", "extensions/negotiate")
                .containsEntry("mcp.extension_id", TASKS)
                .containsEntry("mcp.extension_version", "2");
        assertThat(request.getValue().getMetadata())
                .containsEntry("mcp.operation", "extensions/negotiate")
                .containsEntry("mcp.extension_id", TASKS)
                .containsEntry("mcp.extension_version", "2");
    }

    @Test
    void aPolicyDenialRefusesTheExtensionAndRecordsThePolicy() {
        when(policy.evaluate(any(), any())).thenReturn(PolicyDecision.deny("no tasks here", "pol-1", "no-tasks"));

        assertThat(governor.negotiate(Map.of(TASKS, Map.of()), CALLER)).isEmpty();

        var event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo(McpExtensionGovernor.DENIED_EVENT);
        assertThat(event.getValue().payload())
                .containsEntry("reason", "policy_denied")
                .containsEntry("policy_id", "pol-1")
                .containsEntry("rule_id", "no-tasks")
                .containsEntry("deny_reason", "no tasks here");
    }

    @Test
    void aPolicyThatCannotBeEvaluatedRefusesTheExtension() {
        when(policy.evaluate(any(), any())).thenThrow(new IllegalStateException("broken"));

        assertThat(governor.negotiate(Map.of(TASKS, Map.of()), CALLER)).isEmpty();

        var event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(event.capture());
        assertThat(event.getValue().payload()).containsEntry("reason", "policy_error");
    }

    @Test
    void anExtensionTheAllowListRefusesNeverReachesThePolicy() {
        assertThat(governor.negotiate(Map.of("com.example/charts", Map.of()), CALLER)).isEmpty();

        verify(policy, never()).evaluate(any(), any());
    }
}
