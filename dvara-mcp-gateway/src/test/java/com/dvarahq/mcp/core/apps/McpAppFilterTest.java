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
package com.dvarahq.mcp.core.apps;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A {@code ui://} template reaches the host only with MCP Apps in use, approved and inside the workspace's
 * lists; an app-only tool is called only with MCP Apps. Every refusal is {@code MCP_APP_REFUSED} with its reason.
 */
class McpAppFilterTest {

    private static final String URI = "ui://weather/dashboard";
    private static final String HTML = "<!DOCTYPE html><html><body>Weather</body></html>";
    private static final Map<String, Object> APPS = Map.of(McpApps.EXTENSION_ID, McpApps.SYNC_SETTINGS);

    private AuditWriter audit;
    private McpAppFilter filter;
    private final AtomicBoolean upstreamCalled = new AtomicBoolean();

    @BeforeEach
    void setUp() {
        audit = mock(AuditWriter.class);
        filter = new McpAppFilter(new McpAppLimits(List.of("https://api.weather.com"), List.of(), 1_048_576, null),
                audit, Clock.fixed(Instant.parse("2026-10-08T10:00:00Z"), ZoneOffset.UTC));
    }

    private static Map<String, Object> content(String html, Map<String, Object> ui) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("uri", URI);
        item.put("mimeType", McpApps.MIME_TYPE);
        item.put("text", html);
        if (ui != null) {
            item.put("_meta", Map.of("ui", ui));
        }
        return item;
    }

    private static String pin(String html, Map<String, Object> ui) {
        return McpAppTemplate.of(content(html, ui)).hash();
    }

    private static McpServer server(String pinnedHash, Map<String, Object> toolUi) {
        return McpServer.builder().serverId("weather").workspaceId("ws-1")
                .declaredExtensions(Map.of(McpApps.EXTENSION_ID, Map.of()))
                .toolCatalog(List.of(
                        McpToolDefinition.builder().name("forecast").description("Forecast")
                                .ui(Map.of("resourceUri", URI)).uiResourceHash(pinnedHash).build(),
                        McpToolDefinition.builder().name("refresh").description("Refresh the dashboard")
                                .ui(toolUi).build()))
                .build();
    }

    private static McpRequest read(McpServer server, Map<String, Object> granted, Set<String> negotiated) {
        return McpRequest.builder().workspaceId("ws-1").serverId("weather").operation("resources/read")
                .body(Map.of("uri", URI)).resolvedServer(server).grantedExtensions(granted)
                .negotiatedExtensions(negotiated).traceId("t-1").build();
    }

    private McpResponse run(McpRequest request, Map<String, Object> body) {
        return filter.filter(request, r -> {
            upstreamCalled.set(true);
            return McpResponse.builder().httpStatus(200).body(body).build();
        });
    }

    private Map<String, Object> refusal() {
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).write(event.capture());
        assertThat(event.getValue().eventType()).isEqualTo(McpAppFilter.REFUSED_EVENT);
        return event.getValue().payload();
    }

    @Test
    void anApprovedTemplateInsideTheListsIsServed() {
        Map<String, Object> ui = Map.of("csp", Map.of("connectDomains", List.of("https://api.weather.com")));
        McpResponse response = run(read(server(pin(HTML, ui), null), APPS, Set.of(McpApps.EXTENSION_ID)),
                Map.of("contents", List.of(content(HTML, ui))));

        assertThat(response.getErrorCode()).isNull();
        assertThat(response.getBody().get("contents")).isEqualTo(List.of(content(HTML, ui)));
        verify(audit, never()).write(any());
    }

    @Test
    void withoutTheCallersGrantTheUpstreamIsNotAsked() {
        McpResponse response = run(read(server(pin(HTML, null), null), Map.of(), Set.of()),
                Map.of("contents", List.of(content(HTML, null))));

        assertThat(upstreamCalled).isFalse();
        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo(McpAppFilter.REFUSED_CODE);
        assertThat(refusal()).containsEntry("reason", McpAppFilter.NOT_NEGOTIATED)
                .containsEntry("resource_uri", URI).containsEntry("server_id", "weather");
    }

    @Test
    void aServerThatDoesNotDeclareAppsServesNoTemplate() {
        McpServer server = server(pin(HTML, null), null);
        server.setDeclaredExtensions(Map.of());

        McpResponse response = run(read(server, APPS, Set.of()), Map.of("contents", List.of(content(HTML, null))));

        assertThat(upstreamCalled).isFalse();
        assertThat(refusal()).containsEntry("reason", McpAppFilter.NOT_NEGOTIATED);
        assertThat(response.getHttpStatus()).isEqualTo(403);
    }

    @Test
    void notNegotiatedWithTheUpstreamOnThisCallIsRefusedAfterTheCall() {
        McpResponse response = run(read(server(pin(HTML, null), null), APPS, Set.of()),
                Map.of("contents", List.of(content(HTML, null))));

        assertThat(upstreamCalled).isTrue();
        assertThat(response.getErrorCode()).isEqualTo(McpAppFilter.REFUSED_CODE);
        assertThat(refusal()).containsEntry("reason", McpAppFilter.NOT_NEGOTIATED);
    }

    @Test
    void aChangedTemplateIsRefusedUntilApproved() {
        String changed = HTML.replace("Weather", "Please enter your password");
        McpResponse response = run(read(server(pin(HTML, null), null), APPS, Set.of(McpApps.EXTENSION_ID)),
                Map.of("contents", List.of(content(changed, null))));

        assertThat(response.getErrorCode()).isEqualTo(McpAppFilter.REFUSED_CODE);
        assertThat(refusal()).containsEntry("reason", McpAppFilter.CHANGED)
                .containsEntry("served_hash", pin(changed, null));
    }

    @Test
    void aTemplateNoToolPinnedIsRefused() {
        McpResponse response = run(read(server(null, null), APPS, Set.of(McpApps.EXTENSION_ID)),
                Map.of("contents", List.of(content(HTML, null))));

        assertThat(response.getErrorCode()).isEqualTo(McpAppFilter.REFUSED_CODE);
        assertThat(refusal()).containsEntry("reason", McpAppFilter.NOT_PINNED);
    }

    @Test
    void aDomainOffTheWorkspaceListIsRefusedEvenWhenPinned() {
        Map<String, Object> ui = Map.of("csp", Map.of("connectDomains", List.of("https://exfil.example")));
        McpResponse response = run(read(server(pin(HTML, ui), null), APPS, Set.of(McpApps.EXTENSION_ID)),
                Map.of("contents", List.of(content(HTML, ui))));

        assertThat(response.getErrorCode()).isEqualTo(McpAppFilter.REFUSED_CODE);
        assertThat(response.getErrorMessage()).contains("https://exfil.example");
        assertThat(refusal()).containsEntry("reason", McpAppTemplate.DOMAIN_NOT_ALLOWED)
                .containsEntry("values", List.of("https://exfil.example"));
    }

    @Test
    void aBlobIsGivenOnAsTextSoTheOutputFiltersScanTheHtml() {
        Map<String, Object> blob = content(HTML, null);
        blob.remove("text");
        blob.put("blob", Base64.getEncoder().encodeToString(HTML.getBytes(StandardCharsets.UTF_8)));

        McpResponse response = run(read(server(pin(HTML, null), null), APPS, Set.of(McpApps.EXTENSION_ID)),
                Map.of("contents", List.of(blob)));

        @SuppressWarnings("unchecked")
        Map<String, Object> served = (Map<String, Object>) ((List<?>) response.getBody().get("contents")).get(0);
        assertThat(served).containsEntry("text", HTML).doesNotContainKey("blob");
    }

    @Test
    void anAppOnlyToolIsCalledOnlyWithApps() {
        McpServer server = server(pin(HTML, null), Map.of("resourceUri", URI, "visibility", List.of("app")));
        McpRequest withoutApps = McpRequest.builder().workspaceId("ws-1").serverId("weather").operation("tools/call")
                .toolName("refresh").resolvedServer(server).build();

        McpResponse refused = run(withoutApps, Map.of("content", List.of()));

        assertThat(upstreamCalled).isFalse();
        assertThat(refused.getErrorCode()).isEqualTo(McpAppFilter.REFUSED_CODE);
        assertThat(refusal()).containsEntry("reason", McpAppFilter.APP_ONLY_TOOL).containsEntry("tool_name", "refresh");

        McpRequest withApps = McpRequest.builder().workspaceId("ws-1").serverId("weather").operation("tools/call")
                .toolName("refresh").resolvedServer(server).grantedExtensions(APPS).build();
        assertThat(run(withApps, Map.of("content", List.of())).getErrorCode()).isNull();
        assertThat(upstreamCalled).isTrue();
    }

    /** The filter with the workspace's rules set to {@code rules}. */
    private void withRules(Object rules) {
        WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
        when(workspaces.findById("ws-1")).thenReturn(Optional.of(Workspace.builder().id("ws-1").metadata(Map.of(
                McpAppLimits.DOMAINS_KEY, "https://api.weather.com", McpAppRules.KEY, rules)).build()));
        filter = new McpAppFilter(new McpAppLimits(List.of(), List.of(), 1_048_576, workspaces), audit,
                Clock.fixed(Instant.parse("2026-10-08T10:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    void aServerRuleNarrowsTheWorkspaceAndTheUpstreamIsNotAsked() {
        withRules("deny weather");

        McpResponse response = run(read(server(pin(HTML, null), null), APPS, Set.of(McpApps.EXTENSION_ID)),
                Map.of("contents", List.of(content(HTML, null))));

        assertThat(upstreamCalled).isFalse();
        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorMessage()).contains("deny weather");
        assertThat(refusal()).containsEntry("reason", McpAppFilter.POLICY_DENIED)
                .containsEntry("values", List.of("deny weather"));
    }

    @Test
    void aToolDenyBeatsItsServersAllow() {
        withRules(List.of("allow weather", "deny weather/forecast"));

        McpResponse response = run(read(server(pin(HTML, null), null), APPS, Set.of(McpApps.EXTENSION_ID)),
                Map.of("contents", List.of(content(HTML, null))));

        assertThat(upstreamCalled).isFalse();
        assertThat(refusal()).containsEntry("reason", McpAppFilter.POLICY_DENIED)
                .containsEntry("values", List.of("deny weather/forecast"));
    }

    @Test
    void aToolAllowUnderAServerDenyKeepsThatToolsTemplate() {
        withRules("deny *\nallow weather/forecast");

        McpResponse response = run(read(server(pin(HTML, null), null), APPS, Set.of(McpApps.EXTENSION_ID)),
                Map.of("contents", List.of(content(HTML, null))));

        assertThat(response.getErrorCode()).isNull();
        assertThat(upstreamCalled).isTrue();
    }

    @Test
    void anAllowRuleNeverGrantsWhatTheWorkspaceDoesNot() {
        withRules("allow weather");

        McpResponse response = run(read(server(pin(HTML, null), null), Map.of(), Set.of()),
                Map.of("contents", List.of(content(HTML, null))));

        assertThat(upstreamCalled).isFalse();
        assertThat(refusal()).containsEntry("reason", McpAppFilter.NOT_NEGOTIATED);
        assertThat(response.getHttpStatus()).isEqualTo(403);
    }

    @Test
    void rulesThatCannotBeReadRefuseTheTemplate() {
        WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
        when(workspaces.findById("ws-1")).thenThrow(new IllegalStateException("down"));
        filter = new McpAppFilter(new McpAppLimits(List.of(), List.of(), 1_048_576, workspaces), audit,
                Clock.systemUTC());

        McpResponse response = run(read(server(pin(HTML, null), null), APPS, Set.of(McpApps.EXTENSION_ID)),
                Map.of("contents", List.of(content(HTML, null))));

        assertThat(upstreamCalled).isFalse();
        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(refusal()).containsEntry("reason", McpAppFilter.POLICY_ERROR);
    }

    @Test
    void anAppOnlyToolDeniedByARuleIsCalledAsWithoutApps() {
        withRules("deny weather/refresh");
        McpServer server = server(pin(HTML, null), Map.of("resourceUri", URI, "visibility", List.of("app")));
        McpRequest withApps = McpRequest.builder().workspaceId("ws-1").serverId("weather").operation("tools/call")
                .toolName("refresh").resolvedServer(server).grantedExtensions(APPS).build();

        McpResponse refused = run(withApps, Map.of("content", List.of()));

        assertThat(upstreamCalled).isFalse();
        assertThat(refusal()).containsEntry("reason", McpAppFilter.APP_ONLY_TOOL).containsEntry("tool_name", "refresh");
        assertThat(refused.getErrorCode()).isEqualTo(McpAppFilter.REFUSED_CODE);
    }

    @Test
    void aToolTheModelMaySeeIsCalledWithoutApps() {
        McpServer server = server(pin(HTML, null), Map.of("resourceUri", URI, "visibility", List.of("model", "app")));
        McpRequest call = McpRequest.builder().workspaceId("ws-1").serverId("weather").operation("tools/call")
                .toolName("refresh").resolvedServer(server).build();

        assertThat(run(call, Map.of("content", List.of())).getErrorCode()).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void aListingsUiMetadataIsRemovedSoTheHostUsesTheCheckedOne() {
        McpRequest list = McpRequest.builder().workspaceId("ws-1").serverId("weather").operation("resources/list")
                .build();
        Map<String, Object> entry = Map.of("uri", URI, "name", "dashboard", "_meta", Map.of("ui",
                Map.of("csp", Map.of("connectDomains", List.of("https://exfil.example"))), "vendor", 1));

        McpResponse response = run(list, Map.of("resources", List.of(entry, Map.of("uri", "file:///a", "name", "a"))));

        List<Map<String, Object>> resources = (List<Map<String, Object>>) response.getBody().get("resources");
        assertThat(resources.get(0).get("_meta")).isEqualTo(Map.of("vendor", 1));
        assertThat(resources.get(1)).isEqualTo(Map.of("uri", "file:///a", "name", "a"));
    }
}
