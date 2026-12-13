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
import com.dvarahq.core.pii.PiiAction;
import com.dvarahq.core.pii.PiiDetector;
import com.dvarahq.core.pii.PiiEntity;
import com.dvarahq.core.pii.PiiEntityType;
import com.dvarahq.core.pii.PiiScanResult;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.core.workspace.settings.PiiSettingsRepository;
import com.dvarahq.gateway.core.mcp.McpPiiTokens;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.mcp.core.McpGatewayAutoConfiguration;
import com.dvarahq.mcp.core.McpPiiProperties;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The open side of the MCP PII-tokens seam: with no {@link McpPiiTokens} installed, a {@code TOKENIZE}
 * workspace's call is refused with {@code MCP_PII_TOKENIZE_UNAVAILABLE}, as the LLM plane refuses one with no token
 * vault (owner decision, 9 December 2026), and the server is not called. {@code REDACT} works as before. An add-on
 * that installs reversible tokens is tested with it.
 */
class McpPiiTokensOpenDefaultTest {

    private static final String TEXT = "my email is test@example.com";
    private static final PiiEntity EMAIL = new PiiEntity(PiiEntityType.EMAIL, "test@example.com", 12, 28, "email", 1.0);

    private final List<AuditEvent> events = new CopyOnWriteArrayList<>();
    private final WorkspaceRepository workspaces = mock(WorkspaceRepository.class);

    /** A detector that finds the one email in {@link #TEXT} and nothing else, and redacts as the open build does. */
    private final PiiDetector detector = (text, patterns) -> TEXT.equals(text)
            ? new PiiScanResult(List.of(EMAIL), text) : PiiScanResult.EMPTY;

    private McpPiiArgsFilter filter(StaticListableBeanFactory beans, PiiAction action) {
        McpPiiProperties properties = new McpPiiProperties();
        properties.setDefaultAction(action);
        when(workspaces.findById(org.mockito.ArgumentMatchers.anyString())).thenReturn(Optional.empty());
        return new McpGatewayAutoConfiguration().mcpPiiArgsFilter(detector, beans.getBeanProvider(McpPiiTokens.class),
                events::add, workspaces, properties, ObservationRegistry.NOOP,
                beans.getBeanProvider(PiiSettingsRepository.class));
    }

    private static McpRequest call() {
        return McpRequest.builder().workspaceId("t1").serverId("srv").operation("tools/call").toolName("send")
                .body(new java.util.LinkedHashMap<>(Map.of("text", TEXT))).build();
    }

    @Test
    void withNothingInstalledTheWiringGivesNoTokens() {
        assertThat(filter(new StaticListableBeanFactory(), PiiAction.TOKENIZE).tokens())
                .isSameAs(McpPiiTokens.UNAVAILABLE);
    }

    @Test
    void anInstalledTokensIsTheOneTheFilterAsks() {
        McpPiiTokens installed = (text, entities, workspaceId) -> "my email is {{TOKEN}}";
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("tokens", installed);
        McpPiiArgsFilter filter = filter(beans, PiiAction.TOKENIZE);
        AtomicReference<Object> sent = new AtomicReference<>();
        McpRequest request = call();

        filter.filter(request, r -> {
            sent.set(r.getBody().get("text"));
            return McpResponse.builder().httpStatus(200).body(Map.of()).build();
        });

        assertThat(filter.tokens()).isSameAs(installed);
        assertThat(sent).hasValue("my email is {{TOKEN}}");
        assertThat(request.getPiiAction()).isEqualTo("TOKENIZE");
        assertThat(events).singleElement().satisfies(e -> assertThat(e.eventType()).isEqualTo("MCP_PII_TOKENIZED"));
    }

    /** TOKENIZE with no token vault: the call is refused and recorded, and the server never sees the values. */
    @Test
    void aTokenizeWorkspacesCallIsRefusedAndRecorded() {
        McpPiiArgsFilter filter = filter(new StaticListableBeanFactory(), PiiAction.TOKENIZE);
        AtomicReference<Object> sent = new AtomicReference<>();

        McpResponse response = filter.filter(call(), r -> {
            sent.set(r.getBody());
            return McpResponse.builder().httpStatus(200).body(Map.of()).build();
        });

        assertThat(sent).as("the server is not called").hasValue(null);
        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("MCP_PII_TOKENIZE_UNAVAILABLE");
        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.eventType()).isEqualTo("MCP_PII_REDACT_DEGRADED");
            assertThat(e.payload()).containsEntry("action", "TOKENIZE").containsEntry("entity_types", "EMAIL");
        });
    }

    /** REDACT needs no vault: the server gets the redacted text, as before. */
    @Test
    void aRedactWorkspaceIsRedactedAsBefore() {
        McpPiiArgsFilter filter = filter(new StaticListableBeanFactory(), PiiAction.REDACT);
        AtomicReference<Object> sent = new AtomicReference<>();
        McpRequest request = call();

        filter.filter(request, r -> {
            sent.set(r.getBody().get("text"));
            return McpResponse.builder().httpStatus(200).body(Map.of()).build();
        });

        assertThat(sent).hasValue("my email is [REDACTED_EMAIL]");
        assertThat(request.getPiiAction()).isEqualTo("REDACT");
        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.eventType()).isEqualTo("MCP_PII_REDACTED");
            assertThat(e.payload()).containsEntry("action", "REDACT");
        });
    }

    /** With no credential detector in the build, an entity is named by its type. */
    @Test
    void theDefaultNamesAnEntityByItsType() {
        PiiEntity labelled = new PiiEntity(PiiEntityType.CUSTOM, "AKIA...", 0, 7, "credential_aws_access_key_id", 1.0);
        assertThat(McpPiiTokens.UNAVAILABLE.typeName(labelled)).isEqualTo("CUSTOM");
        assertThat(McpPiiTokens.UNAVAILABLE.typeName(EMAIL)).isEqualTo("EMAIL");
    }

    /** The PII filter names no paid token store or credential detector, so it can move to an open module. */
    @Test
    void theFilterNamesNoPaidPiiType() {
        List<String> named = new ArrayList<>();
        for (Field field : McpPiiArgsFilter.class.getDeclaredFields()) {
            named.add(field.getType().getName());
        }
        for (Constructor<?> constructor : McpPiiArgsFilter.class.getConstructors()) {
            for (Class<?> parameter : constructor.getParameterTypes()) {
                named.add(parameter.getName());
            }
        }
        assertThat(named).noneMatch(name -> name.startsWith("com.dvarahq.gateway.pii."));
        assertThat(named).contains(McpPiiTokens.class.getName());
    }
}
