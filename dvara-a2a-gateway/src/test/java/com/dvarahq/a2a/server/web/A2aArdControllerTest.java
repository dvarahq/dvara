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
package com.dvarahq.a2a.server.web;

import com.dvarahq.a2a.core.A2aDiscoveryProperties;
import com.dvarahq.a2a.core.A2aDoorwayControls;
import com.dvarahq.a2a.core.filter.A2aAuthFilter;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.auth.ServiceTokenVerifier;
import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.apikey.ApiKeyGenerator;
import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.apikey.ApiKeyStatus;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.core.workspace.WorkspaceStatus;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.registry.RegistryListing;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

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
 * The ARD static manifest on the gateway: off by default, the caller's own workspace only, the gateway's served
 * card URL only, and valid against the ARD entry schema.
 *
 * <p>The schema in {@code src/test/resources/registry/ard-entry.schema-v0.91.json} is a copy of
 * https://github.com/ards-project/ard-spec/blob/main/spec/schemas/ard-entry.schema.json (ARD v0.91, "Proposal",
 * repository HEAD b76f235), fetched 2026-10-10. The manifest is checked against its {@code ArdManifest} definition.
 */
class A2aArdControllerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String PEER_A = "https://peer-a.internal.example/a2a";
    private static final String PEER_OTHER = "https://other-tenant.internal.example/a2a";

    private ApiKeyRepository apiKeys;
    private A2aAgentRepository agents;
    private WorkspaceRepository workspaces;
    private A2aDiscoveryProperties properties;
    private final List<A2aAgent> all = new ArrayList<>();

    /** What the stubbed service-token check answers, by token. */
    private final Map<String, ServiceTokenVerifier.Outcome> tokens = new java.util.HashMap<>();
    private final ServiceTokenVerifier serviceTokens = token -> tokens.getOrDefault(token,
            new ServiceTokenVerifier.NotService());
    private final List<AuditEvent> a2aAudit = new ArrayList<>();
    private final List<AuditEvent> sharedAuditEvents = new ArrayList<>();
    private final com.dvarahq.core.audit.AuditWriter sharedAudit = sharedAuditEvents::add;

    private String keyA;
    private String keyOther;
    private String keyMcpOnly;
    private String keySendOnly;

    @BeforeEach
    void setUp() {
        apiKeys = mock(ApiKeyRepository.class);
        keyA = key("key-a", "ws-a", List.of());
        keyOther = key("key-b", "ws-b", List.of());
        keyMcpOnly = key("key-mcp", "ws-a", List.of("mcp:read"));
        keySendOnly = key("key-send", "ws-a", List.of("a2a:send"));

        all.add(agent("ws-a", "planner", PEER_A, A2aAgentStatus.ACTIVE, List.of("plan"),
                RegistryListing.builder().name("Trip Planner").description("Plans trips").version("2.1.0")
                        .capabilities(List.of("plan", "book", "cancel")).trustState("VERIFIED").build(),
                List.of("travel")));
        all.add(agent("ws-a", "summariser", PEER_A, A2aAgentStatus.ACTIVE, List.of(), null, null));
        all.add(agent("ws-a", "paused", PEER_A, A2aAgentStatus.SUSPENDED, List.of(), null, null));
        all.add(agent("ws-b", "payroll", PEER_OTHER, A2aAgentStatus.ACTIVE, List.of(),
                RegistryListing.builder().name("Payroll").build(), null));
        agents = mock(A2aAgentRepository.class);
        when(agents.findByWorkspaceId(anyString())).thenAnswer(inv -> all.stream()
                .filter(a -> a.getWorkspaceId().equals(inv.getArgument(0))).toList());

        workspaces = mock(WorkspaceRepository.class);
        when(workspaces.findById(anyString())).thenAnswer(inv -> Optional.of(Workspace.builder()
                .id(inv.getArgument(0)).status(WorkspaceStatus.ACTIVE).build()));

        properties = new A2aDiscoveryProperties();
        properties.getArd().setEnabled(true);
        properties.getArd().setPublisher("agents.acme.com");
    }

    private String key(String id, String workspaceId, List<String> scopes) {
        String raw = ApiKeyGenerator.generatePlaintext();
        when(apiKeys.findByKeyHash(ApiKeyGenerator.hash(raw))).thenReturn(Optional.of(ApiKey.builder()
                .id(id).workspaceId(workspaceId).name(id).status(ApiKeyStatus.ACTIVE).scopes(scopes)
                .createdAt(Instant.now()).build()));
        return raw;
    }

    private static A2aAgent agent(String workspaceId, String agentId, String endpoint, A2aAgentStatus status,
                                  List<String> allow, RegistryListing listing, List<String> tags) {
        return A2aAgent.builder().id("row-" + agentId).workspaceId(workspaceId).agentId(agentId)
                .endpointUrl(endpoint).status(status).skillsAllowList(allow).listing(listing).tags(tags)
                .credentialRef("vault:secret/" + agentId).owner("owner-" + agentId).ownerContact("ops@acme.example")
                .agentPublicKey("pinned-key-" + agentId)
                .build();
    }

    private <T> ObjectProvider<T> provider(Class<T> type, T value) {
        StaticListableBeanFactory factory = new StaticListableBeanFactory();
        if (value != null) {
            factory.addBean(type.getSimpleName(), value);
        }
        return factory.getBeanProvider(type);
    }

    private MvcResult call(String rawKey) throws Exception {
        // The chain's own auth step, as the gateway wires it: API keys and service tokens alike.
        A2aAuthFilter auth = new A2aAuthFilter(apiKeys, workspaces);
        auth.setAuditWriter(sharedAudit);
        auth.setServiceTokens(serviceTokens);
        A2aArdController controller = new A2aArdController(
                provider(A2aDiscoveryProperties.class, properties),
                provider(A2aDoorwayControls.class, new A2aDoorwayControls(auth, null, null)),
                provider(A2aAgentRepository.class, agents),
                provider(A2aAuditWriter.class, a2aAudit::add));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new A2aGatewayExceptionAdvice()).build();
        var request = get("/a2a/.well-known/ard.json");
        if (rawKey != null) {
            request.header("Authorization", "Bearer " + rawKey);
        }
        return mvc.perform(request).andReturn();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> entries(MvcResult result) throws Exception {
        Map<String, Object> body = JSON.readValue(result.getResponse().getContentAsString(), Map.class);
        return (List<Map<String, Object>>) body.get("entries");
    }

    @Test
    void offByDefault_theManifestIs404_evenForAGoodKey() throws Exception {
        properties = new A2aDiscoveryProperties();
        assertThat(properties.getArd().isEnabled()).isFalse();
        assertThat(call(keyA).getResponse().getStatus()).isEqualTo(404);
    }

    @Test
    void theManifest_isTheCallersActiveAgents_andNothingOfAnotherWorkspace() throws Exception {
        MvcResult a = call(keyA);
        assertThat(a.getResponse().getStatus()).isEqualTo(200);
        assertThat(entries(a)).extracting(e -> e.get("identifier")).containsExactly(
                "urn:air:agents.acme.com:ws-a:planner", "urn:air:agents.acme.com:ws-a:summariser");
        assertThat(a.getResponse().getContentAsString()).doesNotContain("payroll", "Payroll", "ws-b", "paused");

        MvcResult b = call(keyOther);
        assertThat(entries(b)).extracting(e -> e.get("identifier"))
                .containsExactly("urn:air:agents.acme.com:ws-b:payroll");
        assertThat(b.getResponse().getContentAsString()).doesNotContain("planner", "summariser");
    }

    @Test
    void anEntry_pointsAtTheGatewaysCard_andListsOnlyAllowedSkills() throws Exception {
        Map<String, Object> planner = entries(call(keyA)).get(0);
        assertThat(planner)
                .containsEntry("displayName", "Trip Planner")
                .containsEntry("type", "application/a2a-agent-card+json")
                .containsEntry("url", "http://localhost/a2a/planner/.well-known/agent-card.json")
                .containsEntry("description", "Plans trips")
                .containsEntry("version", "2.1.0")
                .containsEntry("capabilities", List.of("plan"))
                .containsEntry("tags", List.of("travel"))
                .doesNotContainKey("trustManifest");
        assertThat(planner.get("metadata")).isEqualTo(Map.of("dvara.agentId", "planner",
                "dvara.cardTrustState", "VERIFIED"));

        Map<String, Object> summariser = entries(call(keyA)).get(1);
        assertThat(summariser).containsEntry("displayName", "summariser").doesNotContainKey("capabilities");
    }

    @Test
    void noEntryCarriesThePeersAddressCredentialOwnerOrKey() throws Exception {
        String body = call(keyA).getResponse().getContentAsString();
        assertThat(body).doesNotContain(PEER_A, "peer-a", "internal.example", "vault:", "owner-", "ops@acme",
                "pinned-key", "row-");
    }

    @Test
    void theManifest_isValidAgainstTheArdSchema() throws Exception {
        ObjectNode schema;
        try (InputStream in = getClass().getResourceAsStream("/registry/ard-entry.schema-v0.91.json")) {
            schema = (ObjectNode) JSON.readTree(in);
        }
        schema.put("$ref", "#/$defs/ArdManifest");
        SchemaRegistry registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12,
                b -> b.schemaLoader(l -> l.fetchRemoteResources(false)));
        Schema manifest = registry.getSchema(schema);

        JsonNode served = JSON.readTree(call(keyA).getResponse().getContentAsString());
        assertThat(manifest.validate(served)).isEmpty();

        // The check can fail: an entry with both url and data is refused.
        ObjectNode broken = (ObjectNode) served.deepCopy();
        ((ObjectNode) broken.get("entries").get(0)).putObject("data");
        assertThat(manifest.validate(broken)).isNotEmpty();
    }

    @Test
    void aMissingKeyIs401_aKeyThatMayUseNoAgentIs403_andA2aSendIsEnough() throws Exception {
        assertThat(call(null).getResponse().getStatus()).isEqualTo(401);
        assertThat(call("not-a-key").getResponse().getStatus()).isEqualTo(401);

        MvcResult mcp = call(keyMcpOnly);
        assertThat(mcp.getResponse().getStatus()).isEqualTo(403);
        assertThat(mcp.getResponse().getContentAsString()).contains("a2a_scope_denied").doesNotContain("planner");

        assertThat(entries(call(keySendOnly))).hasSize(2);
    }

    @Test
    void aRowOfAnotherWorkspace_isNeverListed_evenWhenTheStoreReturnsIt() throws Exception {
        when(agents.findByWorkspaceId(anyString())).thenReturn(all);
        MvcResult a = call(keyA);
        assertThat(entries(a)).extracting(e -> e.get("identifier")).containsExactly(
                "urn:air:agents.acme.com:ws-a:planner", "urn:air:agents.acme.com:ws-a:summariser");
        assertThat(a.getResponse().getContentAsString()).doesNotContain("payroll");
    }

    @Test
    void aSuspendedWorkspace_isRefused() throws Exception {
        when(workspaces.findById("ws-a")).thenReturn(Optional.of(Workspace.builder().id("ws-a")
                .status(WorkspaceStatus.SUSPENDED).build()));
        MvcResult result = call(keyA);
        assertThat(result.getResponse().getStatus()).isEqualTo(403);
        assertThat(result.getResponse().getContentAsString()).doesNotContain("planner");
    }

    @Test
    void aPublisherOrIdOutsideTheUrnCharacters_isCleaned() {
        assertThat(A2aArdManifest.publisher("agents acme.com/")).isEqualTo("agents-acme.com-");
        assertThat(A2aArdManifest.identifier("p.example", "ws 1", "a/b")).isEqualTo("urn:air:p.example:ws-1:a-b");
    }

    // ---- service credentials, through the same auth step as every other A2A doorway ----

    /** A JWT-shaped token: the auth step asks the service-token check only about a token that looks like one. */
    private String token(String name, String workspaceId, List<String> scopes, String agent) {
        String raw = jwt(name);
        tokens.put(raw, new ServiceTokenVerifier.Service(new ServiceTokenVerifier.ServiceCaller(
                "http://control-plane.example", "agents:" + name, null, workspaceId, scopes, agent, true)));
        return raw;
    }

    private static String jwt(String name) {
        java.util.Base64.Encoder b64 = java.util.Base64.getUrlEncoder().withoutPadding();
        return b64.encodeToString("{\"alg\":\"ES256\"}".getBytes()) + "."
                + b64.encodeToString(("{\"sub\":\"" + name + "\"}").getBytes()) + ".c2ln";
    }

    @Test
    void aServiceTokenWithA2aRead_readsTheManifestOfTheWorkspaceItNames_andTheReadIsAudited() throws Exception {
        MvcResult a = call(token("aw-1", "ws-a", List.of("a2a:read"), "loan-onboarding"));
        assertThat(a.getResponse().getStatus()).as(a.getResponse().getContentAsString()).isEqualTo(200);
        // The same content as an API key of that workspace with a2a:read.
        assertThat(a.getResponse().getContentAsString())
                .isEqualTo(call(key("key-read", "ws-a", List.of("a2a:read"))).getResponse().getContentAsString());
        assertThat(entries(a)).extracting(e -> e.get("identifier")).containsExactly(
                "urn:air:agents.acme.com:ws-a:planner", "urn:air:agents.acme.com:ws-a:summariser");

        AuditEvent read = a2aAudit.get(0);
        assertThat(read.eventType()).isEqualTo("A2A_ARD_MANIFEST_READ");
        assertThat(read.workspaceId()).isEqualTo("ws-a");
        assertThat(read.payload()).containsEntry("principal", "service:agents:aw-1")
                .containsEntry("api_key_id", "service:agents:aw-1")
                .containsEntry("auth_method", "service")
                .containsEntry("calling_agent", "loan-onboarding")
                .containsEntry("entry_count", 2);
        AuditEvent byKey = a2aAudit.get(1);
        assertThat(byKey.payload()).containsEntry("api_key_id", "key-read").containsEntry("auth_method", "api_key")
                .doesNotContainKey("calling_agent");
    }

    @Test
    void aServiceTokenForAnotherWorkspace_seesThatWorkspaceOnly() throws Exception {
        MvcResult b = call(token("aw-b", "ws-b", List.of("a2a:read"), null));
        assertThat(entries(b)).extracting(e -> e.get("identifier"))
                .containsExactly("urn:air:agents.acme.com:ws-b:payroll");
        assertThat(b.getResponse().getContentAsString()).doesNotContain("planner", "summariser", "ws-a");
    }

    @Test
    void aRefusedServiceToken_is401_andIsShownNothing() throws Exception {
        String other = jwt("other-audience");
        tokens.put(other, new ServiceTokenVerifier.Refused(ServiceTokenVerifier.INVALID,
                "The service token was not issued for this gateway"));
        MvcResult result = call(other);
        assertThat(result.getResponse().getStatus()).isEqualTo(401);
        assertThat(result.getResponse().getContentAsString()).contains("a2a_auth_invalid")
                .contains("not issued for this gateway").doesNotContain("planner");
        assertThat(a2aAudit).isEmpty();
    }

    @Test
    void aServiceTokenWithoutA2aRead_isRefusedWithTheScopeCode() throws Exception {
        for (List<String> scopes : List.of(List.of("mcp:read"), List.<String>of(), List.of("a2a:send:planner"))) {
            MvcResult result = call(token("aw-" + scopes.size() + scopes.hashCode(), "ws-a", scopes, null));
            assertThat(result.getResponse().getStatus()).as("scopes %s", scopes).isEqualTo(403);
            assertThat(result.getResponse().getContentAsString()).as("scopes %s", scopes)
                    .contains("a2a_scope_denied").doesNotContain("planner\"", "summariser");
        }
        assertThat(a2aAudit).isEmpty();
    }

    @Test
    void aServiceTokenWithA2aRead_andNarrowSendScopes_isShownOnlyThoseAgents() throws Exception {
        MvcResult result = call(token("aw-narrow", "ws-a", List.of("a2a:read", "a2a:send:planner"), null));
        assertThat(entries(result)).extracting(e -> e.get("identifier"))
                .containsExactly("urn:air:agents.acme.com:ws-a:planner");
    }

    @Test
    void aServiceTokenOfASuspendedWorkspace_isRefused_andTheRefusalIsRecorded() throws Exception {
        when(workspaces.findById("ws-a")).thenReturn(Optional.of(Workspace.builder().id("ws-a")
                .status(WorkspaceStatus.SUSPENDED).build()));
        MvcResult result = call(token("aw-s", "ws-a", List.of("a2a:read"), null));
        assertThat(result.getResponse().getStatus()).isEqualTo(403);
        assertThat(result.getResponse().getContentAsString()).contains("a2a_workspace_suspended")
                .doesNotContain("planner");
        assertThat(sharedAuditEvents).extracting(AuditEvent::eventType).containsExactly("WORKSPACE_SUSPENDED_BLOCK");
    }
}
