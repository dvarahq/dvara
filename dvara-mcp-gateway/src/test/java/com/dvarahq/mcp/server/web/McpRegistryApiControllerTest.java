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
package com.dvarahq.mcp.server.web;

import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.apikey.ApiKeyGenerator;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.apikey.ApiKeyStatus;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.core.workspace.WorkspaceStatus;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.gateway.core.registry.RegistryListing;
import com.dvarahq.mcp.core.auth.McpCallerAuthenticator;
import com.dvarahq.mcp.core.schema.McpToolSchemaValidator;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * The MCP Registry read API on the gateway: off by default, the caller's own workspace only, gateway URLs
 * only, and every entry valid against the official {@code server.json} schema.
 *
 * <p>The schema in {@code src/test/resources/registry/server.schema-2025-12-11.json} is a copy of
 * https://static.modelcontextprotocol.io/schemas/2025-12-11/server.schema.json, fetched 2026-10-10. The list and
 * per-server shapes follow the generic registry API,
 * https://github.com/modelcontextprotocol/registry/blob/main/docs/reference/api/openapi.yaml (ServerList,
 * ServerResponse).
 */
class McpRegistryApiControllerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String UPSTREAM_A = "https://upstream-a.internal.example/mcp";
    private static final String UPSTREAM_B = "https://upstream-b.internal.example/mcp";
    private static final String UPSTREAM_OTHER = "https://other-tenant.internal.example/mcp";

    private ApiKeyRepository apiKeys;
    private McpServerRepository servers;
    private WorkspaceRepository workspaces;
    private McpRegistryApiProperties properties;
    private final List<McpServer> all = new ArrayList<>();

    private String keyA;
    private String keyOther;
    private String keyLlmOnly;
    private String keyCallOnly;

    @BeforeEach
    void setUp() {
        apiKeys = mock(ApiKeyRepository.class);
        keyA = key("key-a", "ws-a", List.of());
        keyOther = key("key-b", "ws-b", List.of());
        keyLlmOnly = key("key-llm", "ws-a", List.of("completions:write"));
        keyCallOnly = key("key-call", "ws-a", List.of("mcp:call"));

        all.add(server("ws-a", "github", UPSTREAM_A, McpServerStatus.ACTIVE, "github-mcp-server", "1.4.2",
                List.of("create_issue", "search")));
        all.add(server("ws-a", "jira", UPSTREAM_B, McpServerStatus.ACTIVE, null, null, List.of("find")));
        all.add(server("ws-a", "paused", UPSTREAM_B, McpServerStatus.SUSPENDED, null, null, List.of()));
        all.add(server("ws-b", "secret-crm", UPSTREAM_OTHER, McpServerStatus.ACTIVE, "crm", "9.9.9",
                List.of("dump_customers")));
        servers = mock(McpServerRepository.class);
        when(servers.findByWorkspaceId(anyString())).thenAnswer(inv -> all.stream()
                .filter(s -> s.getWorkspaceId().equals(inv.getArgument(0))).toList());

        workspaces = mock(WorkspaceRepository.class);
        when(workspaces.findById(anyString())).thenAnswer(inv -> Optional.of(Workspace.builder()
                .id(inv.getArgument(0)).status(WorkspaceStatus.ACTIVE).build()));

        properties = new McpRegistryApiProperties();
        properties.setEnabled(true);
        properties.setNamespace("com.acme.dvara");
    }

    private String key(String id, String workspaceId, List<String> scopes) {
        String raw = ApiKeyGenerator.generatePlaintext();
        when(apiKeys.findByKeyHash(ApiKeyGenerator.hash(raw))).thenReturn(Optional.of(ApiKey.builder()
                .id(id).workspaceId(workspaceId).name(id).status(ApiKeyStatus.ACTIVE).scopes(scopes)
                .createdAt(Instant.now()).build()));
        return raw;
    }

    private static McpServer server(String workspaceId, String serverId, String url, McpServerStatus status,
                                    String infoName, String infoVersion, List<String> tools) {
        return McpServer.builder()
                .id("row-" + serverId).workspaceId(workspaceId).serverId(serverId).url(url)
                .transport(McpTransport.STREAMABLE_HTTP).status(status)
                .credentialRef("vault:secret/" + serverId)
                .command("/usr/local/bin/" + serverId)
                .restBridgeAuthHeader("Bearer upstream-secret-" + serverId)
                .tags(List.of("team:" + workspaceId))
                .toolCatalog(tools.stream().map(t -> McpToolDefinition.builder().name(t).build()).toList())
                .listing(infoName == null && infoVersion == null ? null
                        : RegistryListing.builder().name(infoName).version(infoVersion).build())
                .build();
    }

    private <T> ObjectProvider<T> provider(Class<T> type, T value) {
        StaticListableBeanFactory factory = new StaticListableBeanFactory();
        if (value != null) {
            factory.addBean(type.getSimpleName(), value);
        }
        return factory.getBeanProvider(type);
    }

    private MockMvc mvc() {
        McpRegistryApiController controller = new McpRegistryApiController(
                provider(McpRegistryApiProperties.class, properties),
                provider(McpCallerAuthenticator.class, new McpCallerAuthenticator(apiKeys)),
                provider(ApiKeyRepository.class, apiKeys),
                provider(McpServerRepository.class, servers),
                provider(WorkspaceRepository.class, workspaces));
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    private MvcResult call(String path, String rawKey) throws Exception {
        var request = get(path);
        if (rawKey != null) {
            request.header("Authorization", "Bearer " + rawKey);
        }
        return mvc().perform(request).andReturn();
    }

    private static Map<String, Object> body(MvcResult result) throws Exception {
        return JSON.readValue(result.getResponse().getContentAsString(), new TypeReference<>() { });
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> servers(MvcResult result) throws Exception {
        return (List<Map<String, Object>>) body(result).get("servers");
    }

    @SuppressWarnings("unchecked")
    private static List<String> names(MvcResult result) throws Exception {
        return servers(result).stream().map(s -> (String) ((Map<String, Object>) s.get("server")).get("name")).toList();
    }

    @Test
    void offByDefault_everyPathIs404_evenForAGoodKey() throws Exception {
        properties = new McpRegistryApiProperties();
        assertThat(properties.isEnabled()).isFalse();

        assertThat(call("/mcp/v0.1/servers", keyA).getResponse().getStatus()).isEqualTo(404);
        assertThat(call("/mcp/v0.1/servers/local.dvara/github/versions", keyA).getResponse().getStatus())
                .isEqualTo(404);
        assertThat(call("/mcp/v0.1/servers/local.dvara/github/versions/latest", keyA).getResponse().getStatus())
                .isEqualTo(404);
    }

    @Test
    void theList_isTheCallersActiveServers_andNothingOfAnotherWorkspace() throws Exception {
        MvcResult a = call("/mcp/v0.1/servers", keyA);
        assertThat(a.getResponse().getStatus()).isEqualTo(200);
        assertThat(names(a)).containsExactly("com.acme.dvara/github", "com.acme.dvara/jira");
        assertThat(a.getResponse().getContentAsString()).doesNotContain("secret-crm", "ws-b", "paused");

        MvcResult b = call("/mcp/v0.1/servers", keyOther);
        assertThat(names(b)).containsExactly("com.acme.dvara/secret-crm");
        assertThat(b.getResponse().getContentAsString()).doesNotContain("github", "jira");
    }

    @Test
    void aRowOfAnotherWorkspace_isNeverListed_evenWhenTheStoreReturnsIt() throws Exception {
        when(servers.findByWorkspaceId(anyString())).thenReturn(all);
        MvcResult a = call("/mcp/v0.1/servers", keyA);
        assertThat(names(a)).containsExactly("com.acme.dvara/github", "com.acme.dvara/jira");
        assertThat(a.getResponse().getContentAsString()).doesNotContain("secret-crm");
    }

    @Test
    void anotherWorkspacesServer_isNotFoundByName() throws Exception {
        assertThat(call("/mcp/v0.1/servers/com.acme.dvara/secret-crm/versions", keyA).getResponse().getStatus())
                .isEqualTo(404);
        assertThat(call("/mcp/v0.1/servers/com.acme.dvara/secret-crm/versions/latest", keyA).getResponse()
                .getStatus()).isEqualTo(404);
    }

    @Test
    void noEntryCarriesAnUpstreamAddressCommandOrCredential() throws Exception {
        String body = call("/mcp/v0.1/servers", keyA).getResponse().getContentAsString()
                + call("/mcp/v0.1/servers/com.acme.dvara/github/versions/latest", keyA).getResponse()
                .getContentAsString();
        assertThat(body).doesNotContain(UPSTREAM_A, UPSTREAM_B, "upstream-a", "upstream-b", "internal.example",
                "vault:", "/usr/local/bin", "upstream-secret", "row-");
        assertThat(body).contains("http://localhost/mcp");
    }

    @Test
    @SuppressWarnings("unchecked")
    void everyEntry_isAValidServerJson_andTheListIsAServerList() throws Exception {
        Map<String, Object> schema;
        try (InputStream in = getClass().getResourceAsStream("/registry/server.schema-2025-12-11.json")) {
            schema = JSON.readValue(in, new TypeReference<>() { });
        }
        McpToolSchemaValidator validator = new McpToolSchemaValidator(64, 100_000);

        MvcResult list = call("/mcp/v0.1/servers", keyA);
        assertThat(body(list)).containsKeys("servers", "metadata");
        assertThat((Map<String, Object>) body(list).get("metadata")).containsEntry("count", 2);
        for (Map<String, Object> response : servers(list)) {
            Map<String, Object> server = (Map<String, Object>) response.get("server");
            var outcome = validator.validate(schema, server);
            assertThat(outcome.isValid()).as("%s: %s %s", server.get("name"), outcome.violations(), outcome.problem())
                    .isTrue();
            Map<String, Object> meta = (Map<String, Object>) response.get("_meta");
            assertThat((Map<String, Object>) meta.get(McpRegistryEntries.REGISTRY_META))
                    .containsEntry("status", "active").containsEntry("isLatest", true);
        }
        // The schema check can fail: a name without the slash is refused.
        Map<String, Object> broken = new java.util.LinkedHashMap<>(
                (Map<String, Object>) servers(list).get(0).get("server"));
        broken.put("name", "no-slash");
        assertThat(validator.validate(schema, broken).isValid()).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void anEntry_saysWhatTheServerReported_andWhereItsToolsAre() throws Exception {
        Map<String, Object> github = body(call("/mcp/v0.1/servers/com.acme.dvara/github/versions/latest", keyA));
        Map<String, Object> server = (Map<String, Object>) github.get("server");
        assertThat(server).containsEntry("name", "com.acme.dvara/github")
                .containsEntry("title", "github-mcp-server")
                .containsEntry("version", "1.4.2");
        Map<String, Object> remote = ((List<Map<String, Object>>) server.get("remotes")).get(0);
        // The server's own address, where its tools have their own names
        assertThat(remote).containsEntry("type", "streamable-http").containsEntry("url", "http://localhost/mcp/github");
        Map<String, Object> dvara = (Map<String, Object>) ((Map<String, Object>) github.get("_meta"))
                .get(McpRegistryEntries.DVARA_META);
        assertThat(dvara).containsEntry("serverId", "github").containsEntry("toolPrefix", "github__")
                .containsEntry("workspaceUrl", "http://localhost/mcp")
                .containsEntry("tools", List.of("create_issue", "search"));

        Map<String, Object> jira = body(call("/mcp/v0.1/servers/com.acme.dvara/jira/versions/latest", keyA));
        assertThat((Map<String, Object>) jira.get("server")).containsEntry("version", "0.0.0")
                .doesNotContainKey("title");
    }

    /**
     * Each server's own address is one encoded path segment under /mcp; an id that cannot be one segment keeps
     * the workspace's /mcp.
     */
    @Test
    void theServerUrl_isOneEncodedSegment_orTheWorkspaceEndpoint() {
        assertThat(McpRegistryEntries.serverUrl("https://gw/mcp", "github")).isEqualTo("https://gw/mcp/github");
        assertThat(McpRegistryEntries.serverUrl("https://gw/mcp", "my tools")).isEqualTo("https://gw/mcp/my%20tools");
        assertThat(McpRegistryEntries.serverUrl("https://gw/mcp", "team/tools")).isEqualTo("https://gw/mcp");
        assertThat(McpRegistryEntries.serverUrl("https://gw/mcp", "..")).isEqualTo("https://gw/mcp");
    }

    @Test
    void theVersionPaths_answerLatestAndTheKnownVersionOnly() throws Exception {
        assertThat(call("/mcp/v0.1/servers/com.acme.dvara/github/versions/1.4.2", keyA).getResponse().getStatus())
                .isEqualTo(200);
        MvcResult wrong = call("/mcp/v0.1/servers/com.acme.dvara/github/versions/2.0.0", keyA);
        assertThat(wrong.getResponse().getStatus()).isEqualTo(404);
        assertThat(body(wrong)).containsEntry("error", "Server version not found");
        assertThat(names(call("/mcp/v0.1/servers/com.acme.dvara/github/versions", keyA)))
                .containsExactly("com.acme.dvara/github");
        assertThat(call("/mcp/v0.1/servers/other.namespace/github/versions", keyA).getResponse().getStatus())
                .isEqualTo(404);
    }

    @Test
    @SuppressWarnings("unchecked")
    void paging_usesAnOpaqueCursor_untilThereIsNoNext() throws Exception {
        MvcResult first = call("/mcp/v0.1/servers?limit=1", keyA);
        assertThat(names(first)).containsExactly("com.acme.dvara/github");
        String cursor = (String) ((Map<String, Object>) body(first).get("metadata")).get("nextCursor");
        assertThat(cursor).isNotBlank().doesNotContain("github");

        MvcResult second = call("/mcp/v0.1/servers?limit=1&cursor=" + cursor, keyA);
        assertThat(names(second)).containsExactly("com.acme.dvara/jira");
        assertThat((Map<String, Object>) body(second).get("metadata")).doesNotContainKey("nextCursor");
    }

    @Test
    void searchAndVersion_filterTheList() throws Exception {
        assertThat(names(call("/mcp/v0.1/servers?search=JIR", keyA))).containsExactly("com.acme.dvara/jira");
        assertThat(names(call("/mcp/v0.1/servers?version=1.4.2", keyA))).containsExactly("com.acme.dvara/github");
        assertThat(names(call("/mcp/v0.1/servers?version=latest", keyA))).hasSize(2);
    }

    @Test
    void aMissingKeyIs401_aKeyThatMayUseNoMcpServerIs403_andMcpCallIsEnough() throws Exception {
        assertThat(call("/mcp/v0.1/servers", null).getResponse().getStatus()).isEqualTo(401);
        assertThat(call("/mcp/v0.1/servers", "not-a-key").getResponse().getStatus()).isEqualTo(401);

        MvcResult llm = call("/mcp/v0.1/servers", keyLlmOnly);
        assertThat(llm.getResponse().getStatus()).isEqualTo(403);
        assertThat(llm.getResponse().getContentAsString()).contains("mcp_scope_denied").doesNotContain("github");

        assertThat(names(call("/mcp/v0.1/servers", keyCallOnly))).hasSize(2);
    }

    @Test
    void aSuspendedWorkspace_isRefused() throws Exception {
        when(workspaces.findById("ws-a")).thenReturn(Optional.of(Workspace.builder().id("ws-a")
                .status(WorkspaceStatus.SUSPENDED).build()));
        MvcResult result = call("/mcp/v0.1/servers", keyA);
        assertThat(result.getResponse().getStatus()).isEqualTo(403);
        assertThat(result.getResponse().getContentAsString()).doesNotContain("github");
    }

    @Test
    void theAnswerIsPrivateToTheCaller() throws Exception {
        MvcResult result = call("/mcp/v0.1/servers", keyA);
        assertThat(result.getResponse().getHeader("Cache-Control")).contains("no-store").contains("private");
        assertThat(result.getResponse().getHeader("Vary")).contains("Authorization");
    }
}
