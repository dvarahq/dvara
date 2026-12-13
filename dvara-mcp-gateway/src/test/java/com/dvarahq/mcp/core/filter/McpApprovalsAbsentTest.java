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
import com.dvarahq.gateway.core.mcp.McpApprovals;
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerCache;
import com.dvarahq.gateway.core.mcp.McpSessionKills;
import com.dvarahq.gateway.core.mcp.McpSessionTracker;
import com.dvarahq.gateway.core.mcp.LoopDetector;
import com.dvarahq.gateway.core.mcp.task.McpTaskApproval;
import com.dvarahq.gateway.core.mcp.task.McpTaskRegistry;
import com.dvarahq.gateway.core.workspace.settings.GovernanceRule;
import com.dvarahq.gateway.core.workspace.settings.GovernanceRuleRepository;
import com.dvarahq.mcp.core.McpGatewayAutoConfiguration;
import com.dvarahq.mcp.core.tasks.McpTaskHandles;
import com.dvarahq.mcp.core.tasks.McpTasks;
import com.dvarahq.mcp.server.config.NativeMcpServerConfiguration;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.context.annotation.Bean;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The open side of the approvals add-on: without mcp-gateway-approvals, the MCP plane has no approval step.
 * It registers no filter that holds a call, its task rules check no task call against an approval, and none of its
 * beans needs an approval type to start. A call or task call that must wait for a person is refused instead
 * ({@code McpApprovalStepMissingTest} for calls, here for task calls). The paid side, the module present, is {@code McpApprovalsAddOnTest},
 * {@code McpTaskApprovalBindingTest} and {@code McpListDestructiveMarkTest} in mcp-gateway-approvals.
 */
class McpApprovalsAbsentTest {

    private static final Clock CLOCK = Clock.fixed(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS),
            ZoneOffset.UTC);
    private final McpTaskHandles handles = McpTaskHandles.fromAuditSecret("secret", Duration.ofDays(7), CLOCK);
    private final List<AuditEvent> events = new CopyOnWriteArrayList<>();
    private final List<String> upstream = new ArrayList<>();

    private static McpTaskFilter wired(StaticListableBeanFactory beans) {
        return new McpGatewayAutoConfiguration().mcpTaskFilter(
                beans.getBeanProvider(McpTaskHandles.class), beans.getBeanProvider(AuditWriter.class),
                beans.getBeanProvider(McpTaskRegistry.class), beans.getBeanProvider(McpSessionKills.class), 1000,
                beans.getBeanProvider(McpApprovals.class), beans.getBeanProvider(LoopDetector.class),
                beans.getBeanProvider(McpSessionTracker.class), beans.getBeanProvider(MeterRegistry.class),
                beans.getBeanProvider(McpServerCache.class), beans.getBeanProvider(McpApprovalHolds.class));
    }

    @Test
    void withNothingInstalledTheTaskRulesHaveNoApprovalStep() {
        assertThat(wired(new StaticListableBeanFactory()).approvals()).isNull();
    }

    /** With no approval step, the task rules refuse by the rules that would hold a call. */
    @Test
    void withNothingInstalledTheTaskRulesRefuseByTheHolds() {
        McpApprovalHolds holds = new McpApprovalHolds(null, null, true);
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("holds", holds);
        assertThat(wired(beans).holdsWithoutApprovals()).isSameAs(holds);

        beans.addBean("approvals", new Refusing());
        assertThat(wired(beans).holdsWithoutApprovals()).as("an installed approval step decides").isNull();
    }

    /**
     * With no approval step, a task call whose tool a rule holds is refused and audited, and the upstream server
     * is not asked. {@code tasks/cancel} still goes on.
     */
    @Test
    void withNoApprovalStepATaskCallWhoseToolIsHeldIsRefused() {
        GovernanceRuleRepository rules = mock(GovernanceRuleRepository.class);
        when(rules.valuesOf("ws-1", GovernanceRule.Kind.APPROVAL_TOOL)).thenReturn(List.of());
        when(rules.valuesOf("ws-1", GovernanceRule.Kind.APPROVAL_SERVER)).thenReturn(List.of());
        McpTaskFilter open = new McpTaskFilter(handles, events::add, CLOCK, null, null, 100);
        open.setHoldsWithoutApprovals(new McpApprovalHolds(null, rules, true));
        String handle = create(open);
        when(rules.valuesOf("ws-1", GovernanceRule.Kind.APPROVAL_TOOL)).thenReturn(List.of("slo*"));
        upstream.clear();
        events.clear();

        McpResponse refused = run(open, use(McpTasks.GET, handle));

        assertThat(refused.getHttpStatus()).isEqualTo(403);
        assertThat(refused.getErrorCode()).isEqualTo(McpApprovalStepMissingFilter.CODE);
        assertThat(upstream).as("the upstream server was never asked").isEmpty();
        assertThat(events).anySatisfy(e -> {
            assertThat(e.eventType()).isEqualTo(McpTaskFilter.REFUSED_EVENT);
            assertThat(e.payload()).containsEntry("reason", McpTaskFilter.REASON_APPROVAL_NOT_INSTALLED);
        });
        assertThat(events).anySatisfy(e -> {
            assertThat(e.eventType()).isEqualTo(McpApprovalStepMissingFilter.EVENT);
            assertThat((String) e.payload().get("matched_rules")).contains("tool:slo*");
        });

        run(open, use(McpTasks.CANCEL, handle));
        assertThat(upstream).containsExactly(McpTasks.CANCEL);
    }

    @Test
    void anInstalledApprovalsIsTheOneTheTaskRulesAsk() {
        McpApprovals installed = new Refusing();
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("approvals", installed);

        assertThat(wired(beans).approvals()).isSameAs(installed);
    }

    /**
     * With no approval step, a task call goes on and is not checked against an approval, though the same calls are
     * refused once an approval step that answers "needs approval" is installed.
     */
    @Test
    void withNoApprovalStepATaskCallGoesOnUnchecked() {
        McpTaskFilter open = new McpTaskFilter(handles, events::add, CLOCK, null, null, 100);
        String handle = create(open);
        upstream.clear();

        McpResponse get = run(open, use(McpTasks.GET, handle));

        assertThat(get.getBody()).containsEntry("status", "working");
        assertThat(upstream).containsExactly(McpTasks.GET);
        assertThat(events).noneMatch(e -> e.eventType().contains("APPROVAL"));

        McpTaskFilter paid = new McpTaskFilter(handles, events::add, CLOCK, null, null, 100);
        paid.setApprovals(new Refusing(), null);
        String held = create(paid);
        upstream.clear();
        McpResponse refused = run(paid, use(McpTasks.GET, held));
        assertThat(refused.getErrorCode()).isEqualTo(McpTaskFilter.APPROVAL_NOT_BOUND);
        assertThat(upstream).isEmpty();
    }

    /**
     * The plane registers no filter that holds a call for approval: that filter is the add-on's. Its one approval
     * filter refuses a held call when the add-on is absent, and never holds one.
     */
    @Test
    void thePlaneRegistersNoApprovalFilter() {
        assertThat(Arrays.stream(McpGatewayAutoConfiguration.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(Bean.class))
                .map(Method::getReturnType)
                .filter(McpFilter.class::isAssignableFrom)
                .map(Class::getSimpleName)
                .filter(n -> n.contains("Approval")))
                .containsExactly(McpApprovalStepMissingFilter.class.getSimpleName());
    }

    /** Nothing fails at startup without the add-on: no plane bean needs an approval type, only asks for one. */
    @Test
    void noPlaneBeanNeedsAnApprovalTypeToStart() {
        List<String> needed = new ArrayList<>();
        for (Class<?> config : List.of(McpGatewayAutoConfiguration.class, NativeMcpServerConfiguration.class)) {
            for (Method method : config.getDeclaredMethods()) {
                if (!method.isAnnotationPresent(Bean.class)) {
                    continue;
                }
                for (Parameter parameter : method.getParameters()) {
                    String type = parameter.getType().getName();
                    if (type.endsWith(".ApprovalGate") || type.equals(McpApprovals.class.getName())) {
                        needed.add(config.getSimpleName() + "#" + method.getName() + "(" + type + ")");
                    }
                }
            }
        }
        assertThat(needed).as("a bean that needs an approval type cannot start without the add-on").isEmpty();
    }

    /** The plane's approval use sites name no paid approval type, so they can move to an open module. */
    @Test
    void thePlanesApprovalUseSitesNameNoPaidApprovalType() throws Exception {
        Path main = Path.of("src", "main", "java", "com", "dvarahq", "mcp");
        List<Path> sites = List.of(
                main.resolve("core/filter/McpTaskFilter.java"),
                main.resolve("core/tasks/McpTaskHandles.java"),
                main.resolve("core/McpGatewayAutoConfiguration.java"),
                main.resolve("server/web/DvaraNativeMcpHandler.java"),
                main.resolve("server/config/NativeMcpServerConfiguration.java"),
                main.resolve("core/filter/McpApprovalHolds.java"),
                main.resolve("core/filter/McpApprovalStepMissingFilter.java"));
        for (Path site : sites) {
            assertThat(site).as("run from the mcp-gateway-core module").exists();
            String code = Files.readString(site);
            assertThat(code).as(site + " names the paid approval gate")
                    .doesNotContainPattern("\\bApprovalGate\\b")
                    .doesNotContain("import com.dvarahq.gateway.agentic.filter.McpApprovalGateFilter;")
                    .doesNotContain("new McpApprovalGateFilter(")
                    .doesNotContain("com.dvarahq.gateway.agentic.AgenticProperties");
        }
        try (Stream<String> lines = Files.lines(Path.of("src", "main", "resources", "META-INF", "spring",
                "org.springframework.boot.autoconfigure.AutoConfiguration.imports"))) {
            assertThat(lines).noneMatch(l -> l.contains("Approval"));
        }
    }

    /** An approval step whose rules hold every tool, and whose store binds nothing. */
    private static final class Refusing implements McpApprovals {
        @Override
        public boolean required(String workspaceId, String serverId, McpServer server, String toolName,
                                String sessionId) {
            return true;
        }

        @Override
        public boolean bindTask(String workspaceId, String taskRef, McpTaskApproval approval) {
            return false;
        }

        @Override
        public TaskBindingCheck checkTaskBinding(String workspaceId, String taskRef, McpTaskApproval approval) {
            return TaskBindingCheck.NOT_BOUND;
        }

        @Override
        public void revokeTask(String workspaceId, String taskRef, McpTaskApproval approval, String reason) {
        }

        @Override
        public Duration taskMaxAge() {
            return null;
        }
    }

    private McpResponse run(McpTaskFilter filter, McpRequest request) {
        return filter.filter(request, r -> {
            upstream.add(r.getOperation());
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
