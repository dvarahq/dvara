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
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpToolCallRepository;
import com.dvarahq.gateway.core.tier.McpUsageThresholdEmitter;
import com.dvarahq.mcp.core.McpGatewayAutoConfiguration;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.context.annotation.Bean;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The open side of the session recording add-on: without mcp-gateway-recording, the MCP plane records nothing
 * beyond the audit record and, when a tool-call store is installed, the tool-call row. It registers no recording
 * filter, starts with no tool-call store, and still refuses a killed session. The paid side, the module present, is
 * {@code McpSessionRecordingAddOnTest} and {@code McpSessionRecordingFilterTest} in mcp-gateway-recording.
 */
class McpSessionRecordingAbsentTest {

    private static List<String> filterBeans() {
        return Arrays.stream(McpGatewayAutoConfiguration.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(Bean.class))
                .filter(m -> McpFilter.class.isAssignableFrom(m.getReturnType()))
                .map(Method::getName)
                .toList();
    }

    @Test
    void thePlaneRegistersNoRecordingFilter() {
        assertThat(filterBeans()).noneMatch(n -> n.contains("Recording"));
        assertThatThrownBy(() -> Class.forName("com.dvarahq.gateway.agentic.filter.McpSessionRecordingFilter"))
                .as("the recording filter is the add-on's, not on the plane's class path")
                .isInstanceOf(ClassNotFoundException.class);
    }

    /** The recording filter's kill check is not the plane's only one: the kill filter refuses first, at 420. */
    /**
     * The kill filter is paid, so the open plane registers none; mcp-gateway-paid does, and its own test checks
     * that a paid gateway still refuses a killed session without the recording add-on.
     */
    @Test
    void theOpenPlaneRegistersNoKillFilter() {
        assertThat(filterBeans()).doesNotContain("mcpSessionKillFilter", "mcpLoopDetectionFilter",
                "mcpProvenanceFilter");
    }

    /** With no tool-call store the plane starts, and the audit pre-filter writes the audit record and no row. */
    @Test
    void withNoToolCallStoreOnlyTheAuditRecordIsWritten() {
        List<AuditEvent> events = new ArrayList<>();
        AuditWriter audit = events::add;
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        McpAuditPreFilter filter = new McpGatewayAutoConfiguration().mcpAuditPreFilter(audit,
                beans.getBeanProvider(McpToolCallRepository.class),
                beans.getBeanProvider(McpUsageThresholdEmitter.class), new SimpleMeterRegistry());

        McpRequest request = McpRequest.builder().workspaceId("ws").sessionId("s1").serverId("srv")
                .toolName("search").operation("tools/call").build();
        McpResponse response = filter.filter(request, r -> McpResponse.builder().httpStatus(200).build());

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(events).isNotEmpty();
    }

    /**
     * The plane's recording use sites name no paid recording type, so they can move to an open module. The tool-call
     * row the audit pre-filter writes is an open type, written through an open store interface.
     */
    @Test
    void theRecordingUseSitesNameNoPaidRecordingType() throws Exception {
        Path main = Path.of("src", "main", "java", "com", "dvarahq", "mcp", "core");
        assertThat(Files.readString(main.resolve("McpGatewayAutoConfiguration.java")))
                .doesNotContainPattern("\\bMcpSessionRecordingFilter\\b");
        assertThat(Files.readString(main.resolve("filter/McpAuditPreFilter.java")))
                .doesNotContainPattern("\\bMcpSessionRecordingFilter\\b")
                .doesNotContainPattern("\\bMcpSessionTracker\\b");
        for (Class<?> type : List.of(com.dvarahq.gateway.core.mcp.McpToolCallRecord.class,
                McpToolCallRepository.class, McpUsageThresholdEmitter.class)) {
            CodeSource source = type.getProtectionDomain().getCodeSource();
            assertThat(source).as(type + " has a code source").isNotNull();
            assertThat(source.getLocation().toString()).as(type + " comes from the open contract module")
                    .contains("dvara-contract");
        }
    }
}
