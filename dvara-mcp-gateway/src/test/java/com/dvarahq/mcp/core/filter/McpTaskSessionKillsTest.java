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
import com.dvarahq.gateway.core.mcp.LocalMcpSessionKills;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpSessionKills;
import com.dvarahq.gateway.core.mcp.task.InMemoryMcpTaskRegistry;
import com.dvarahq.gateway.core.mcp.task.McpTaskRegistry;
import com.dvarahq.mcp.core.McpGatewayAutoConfiguration;
import com.dvarahq.mcp.core.tasks.McpTaskHandles;
import com.dvarahq.mcp.core.tasks.McpTasks;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The open side of the MCP session-kill seam: with no {@link McpSessionKills} installed, the task rules know
 * only the kills this gateway made. An add-on
 * that shares kills across gateways is tested with it.
 */
class McpTaskSessionKillsTest {

    private static final Clock CLOCK = Clock.fixed(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS),
            ZoneOffset.UTC);
    private final McpTaskHandles handles = McpTaskHandles.fromAuditSecret("secret", Duration.ofDays(7), CLOCK);
    private final List<AuditEvent> events = new CopyOnWriteArrayList<>();
    private final List<String> upstream = new ArrayList<>();

    @Test
    void withNothingInstalledTheWiringGivesThisGatewaysKillsOnly() {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        McpTaskFilter filter = new McpGatewayAutoConfiguration().mcpTaskFilter(
                beans.getBeanProvider(McpTaskHandles.class), beans.getBeanProvider(com.dvarahq.core.audit.AuditWriter.class),
                beans.getBeanProvider(McpTaskRegistry.class), beans.getBeanProvider(McpSessionKills.class), 1000,
                beans.getBeanProvider(com.dvarahq.gateway.core.mcp.McpApprovals.class),
                beans.getBeanProvider(com.dvarahq.gateway.core.mcp.LoopDetector.class),
                beans.getBeanProvider(com.dvarahq.gateway.core.mcp.McpSessionTracker.class),
                beans.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class),
                beans.getBeanProvider(com.dvarahq.gateway.core.mcp.McpServerCache.class),
                beans.getBeanProvider(McpApprovalHolds.class));

        assertThat(filter.sessionKills()).isInstanceOf(LocalMcpSessionKills.class);
        assertThat(new McpTaskFilter(handles, events::add, CLOCK).sessionKills())
                .isInstanceOf(LocalMcpSessionKills.class);
    }

    @Test
    void anInstalledKillsIsTheOneTheFilterAsks() {
        McpSessionKills installed = McpSessionKills.thisGatewayOnly();
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("kills", installed);
        McpTaskFilter filter = new McpGatewayAutoConfiguration().mcpTaskFilter(
                beans.getBeanProvider(McpTaskHandles.class), beans.getBeanProvider(com.dvarahq.core.audit.AuditWriter.class),
                beans.getBeanProvider(McpTaskRegistry.class), beans.getBeanProvider(McpSessionKills.class), 1000,
                beans.getBeanProvider(com.dvarahq.gateway.core.mcp.McpApprovals.class),
                beans.getBeanProvider(com.dvarahq.gateway.core.mcp.LoopDetector.class),
                beans.getBeanProvider(com.dvarahq.gateway.core.mcp.McpSessionTracker.class),
                beans.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class),
                beans.getBeanProvider(com.dvarahq.gateway.core.mcp.McpServerCache.class),
                beans.getBeanProvider(McpApprovalHolds.class));

        assertThat(filter.sessionKills()).isSameAs(installed);
    }

    /** A kill this gateway made cancels the task at its next call, as on the paid gateway. */
    @Test
    void aKillMadeOnThisGatewayCancelsTheTask() {
        McpTaskFilter filter = new McpTaskFilter(handles, events::add, CLOCK, new InMemoryMcpTaskRegistry(), null, 100);
        String handle = create(filter);
        upstream.clear();
        filter.sessionKills().kill("ws-1", "sess-1");

        McpResponse get = run(filter, use(McpTasks.GET, handle));

        assertThat(upstream).containsExactly(McpTasks.CANCEL);
        assertThat(get.getBody()).containsEntry("status", "cancelled");
        assertThat(events).filteredOn(e -> McpTaskFilter.CANCELLED_EVENT.equals(e.eventType())).singleElement()
                .satisfies(e -> assertThat(e.payload()).containsEntry("reason", McpTaskFilter.REASON_SESSION_KILLED));
    }

    /** Another gateway's default never hears of the kill: the open default is this gateway only. */
    @Test
    void anotherGatewayDoesNotSeeTheKill() {
        McpTaskRegistry shared = new InMemoryMcpTaskRegistry();
        McpTaskFilter here = new McpTaskFilter(handles, events::add, CLOCK, shared, null, 100);
        McpTaskFilter there = new McpTaskFilter(handles, events::add, CLOCK, shared, null, 100);
        String handle = create(here);
        upstream.clear();
        here.sessionKills().kill("ws-1", "sess-1");

        McpResponse get = run(there, use(McpTasks.GET, handle));

        assertThat(get.getBody()).containsEntry("status", "working");
        assertThat(upstream).containsExactly(McpTasks.GET + " session=sess-2");
    }

    /** The task rules name no paid kill index or revocation list, so they can move to an open module. */
    @Test
    void theTaskRulesNameNoPaidKillType() {
        List<String> named = new ArrayList<>();
        for (Field field : McpTaskFilter.class.getDeclaredFields()) {
            named.add(field.getType().getName());
        }
        for (Constructor<?> constructor : McpTaskFilter.class.getConstructors()) {
            for (Class<?> parameter : constructor.getParameterTypes()) {
                named.add(parameter.getName());
            }
        }
        assertThat(named).noneMatch(name -> name.startsWith("com.dvarahq.gateway.core.session.")
                || name.startsWith("com.dvarahq.gateway.core.denylist."));
        assertThat(named).contains(McpSessionKills.class.getName());
    }

    private McpResponse run(McpTaskFilter filter, McpRequest request) {
        return filter.filter(request, r -> {
            upstream.add(r.getOperation() + (r.getSessionId() == null ? "" : " session=" + r.getSessionId()));
            Map<String, Object> body = new LinkedHashMap<>();
            if (McpTasks.AUGMENTED_METHODS.contains(r.getOperation())) {
                body.put("resultType", "task");
                body.put("taskId", "up-1");
                body.put("status", "working");
            } else if (McpTasks.GET.equals(r.getOperation())) {
                body.put("resultType", "complete");
                body.put("taskId", "up-1");
                body.put("status", "working");
            } else {
                body.put("resultType", "complete");
            }
            return McpResponse.builder().httpStatus(200).body(body).build();
        });
    }

    private String create(McpTaskFilter filter) {
        McpRequest call = McpRequest.builder().workspaceId("ws-1").serverId("srv").operation("tools/call")
                .toolName("slow").apiKeyId("k1").authMethod("api_key").sessionId("sess-1").build();
        return (String) run(filter, call).getBody().get("taskId");
    }

    private McpRequest use(String operation, String handle) {
        McpTaskHandles.Handle h = handles.open(handle, "ws-1").handle();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("taskId", h.upstreamTaskId());
        return McpRequest.builder().workspaceId("ws-1").serverId(h.serverId()).operation(operation).apiKeyId("k1")
                .authMethod("api_key").sessionId("sess-2").taskHandle(handle).taskOwner(h.owner()).taskRef(h.ref())
                .body(body).build();
    }
}
