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
package com.dvarahq.mcp.core.upstream;

import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpTransport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Tier-2: REST_BRIDGE connector maps tools/call → HTTP and back, incl. the 4xx→MCP-error rule. */
class RestBridgeUpstreamConnectorTest {

    private static final String SPEC = """
        openapi: 3.0.0
        info: { title: Pet API, version: 1.0.0 }
        paths:
          /pets/{petId}:
            get:
              operationId: getPetById
              parameters:
                - { name: petId, in: path, required: true, schema: { type: integer } }
                - { name: verbose, in: query, schema: { type: boolean } }
          /pets:
            post:
              operationId: createPet
              requestBody:
                content:
                  application/json:
                    schema:
                      type: object
                      properties: { name: { type: string } }
        """;

    private MockRestServiceServer mockServer;
    private RestBridgeUpstreamConnector connector;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        mockServer = MockRestServiceServer.bindTo(builder).build();
        connector = new RestBridgeUpstreamConnector(builder.build(), new OpenApiToolSynthesizer());
    }

    private McpServer server() {
        return McpServer.builder()
                .serverId("petapi").transport(McpTransport.REST_BRIDGE)
                .url("http://api.test").openApiSpec(SPEC).build();
    }

    private McpRequest call(String tool, Map<String, Object> args) {
        return McpRequest.builder()
                .operation("tools/call").toolName(tool)
                .body(Map.of("name", tool, "arguments", args))
                .resolvedCredential("tok").resolvedServer(server()).build();
    }

    @Test
    @SuppressWarnings("unchecked")
    void toolsList_synthesizesFromSpec() {
        McpRequest req = McpRequest.builder().operation("tools/list").resolvedServer(server()).build();

        McpResponse resp = connector.forward(req);

        assertThat(resp.getHttpStatus()).isEqualTo(200);
        List<Map<String, Object>> tools = (List<Map<String, Object>>) resp.getBody().get("tools");
        assertThat(tools).extracting(t -> t.get("name"))
                .containsExactlyInAnyOrder("getPetById", "createPet");
    }

    @Test
    @SuppressWarnings("unchecked")
    void toolsList_reSynthesizesWhenSpecChanges() {
        // Decision #2 (auto-resync): tools/list is synthesized live from the server's current
        // spec (cached per spec-string). When the stored openApiSpec changes — e.g. after an
        // admin update() + config-poll McpServerCache invalidation — the next tools/list must
        // reflect the NEW spec, not stale cached tools from the previous spec.
        String specV2 = """
            openapi: 3.0.0
            info: { title: Pet API, version: 2.0.0 }
            paths:
              /pets:
                get:
                  operationId: listPets
            """;
        McpServer v1 = McpServer.builder().serverId("petapi").transport(McpTransport.REST_BRIDGE)
                .url("http://api.test").openApiSpec(SPEC).build();
        McpServer v2 = McpServer.builder().serverId("petapi").transport(McpTransport.REST_BRIDGE)
                .url("http://api.test").openApiSpec(specV2).build();

        List<Map<String, Object>> before = (List<Map<String, Object>>) connector.forward(
                McpRequest.builder().operation("tools/list").resolvedServer(v1).build()).getBody().get("tools");
        assertThat(before).extracting(t -> t.get("name"))
                .contains("getPetById", "createPet").doesNotContain("listPets");

        List<Map<String, Object>> after = (List<Map<String, Object>>) connector.forward(
                McpRequest.builder().operation("tools/list").resolvedServer(v2).build()).getBody().get("tools");
        assertThat(after).extracting(t -> t.get("name"))
                .contains("listPets").doesNotContain("getPetById", "createPet");
    }

    @Test
    void toolsCall_get_mapsPathAndQueryAndAuth() {
        mockServer.expect(requestTo("http://api.test/pets/123?verbose=true"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer tok"))
                .andRespond(withSuccess("{\"id\":123,\"name\":\"Rex\"}", MediaType.APPLICATION_JSON));

        McpResponse resp = connector.forward(call("getPetById", Map.of("petId", 123, "verbose", true)));

        mockServer.verify();
        assertThat(resp.getHttpStatus()).isEqualTo(200);
        assertThat(resp.getBody().get("content").toString()).contains("Rex");
    }

    /** A server with only the older restBridgeAuthHeader keeps sending the raw credential in that header. */
    @Test
    void toolsCall_legacyRestBridgeAuthHeaderStillCarriesTheRawCredential() {
        mockServer.expect(requestTo("http://api.test/pets/1"))
                .andExpect(header("X-Legacy-Key", "tok"))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers
                        .headerDoesNotExist("Authorization"))
                .andRespond(withSuccess("{\"id\":1}", MediaType.APPLICATION_JSON));
        McpRequest request = call("getPetById", Map.of("petId", 1));
        request.getResolvedServer().setRestBridgeAuthHeader("X-Legacy-Key");

        connector.forward(request);

        mockServer.verify();
    }

    /** The placement and the call's extra headers apply to a bridged call, as to every transport. */
    @Test
    void toolsCall_placementAndCallHeadersAreSent() {
        mockServer.expect(requestTo("http://api.test/pets/1"))
                .andExpect(header("Authorization", "Token tok"))
                .andExpect(header("X-Tenant", "acme"))
                .andRespond(withSuccess("{\"id\":1}", MediaType.APPLICATION_JSON));
        McpRequest request = call("getPetById", Map.of("petId", 1));
        request.getResolvedServer().setUpstreamAuth(com.dvarahq.gateway.core.mcp.McpUpstreamAuth.builder()
                .placement(com.dvarahq.gateway.core.mcp.McpCredentialPlacement.HEADER)
                .headerName("Authorization").scheme("Token").build());
        request.getResolvedServer().setCallHeaders(Map.of("X-Tenant", "acme"));

        connector.forward(request);

        mockServer.verify();
    }

    /** Path and query values are encoded once, as a path segment and a query parameter, not as a form. */
    @Test
    void toolsCall_encodesPathAndQueryValuesOnce() {
        mockServer.expect(requestTo("http://api.test/pets/a%20b%2Fc+d?verbose=x%20y%2Bz"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"id\":1}", MediaType.APPLICATION_JSON));

        McpResponse resp = connector.forward(call("getPetById", Map.of("petId", "a b/c+d", "verbose", "x y+z")));

        mockServer.verify();
        assertThat(resp.getHttpStatus()).isEqualTo(200);
    }

    @Test
    void toolsCall_post_sendsJsonBody() {
        mockServer.expect(requestTo("http://api.test/pets"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.name").value("Rex"))
                .andRespond(withSuccess("{\"id\":1}", MediaType.APPLICATION_JSON));

        McpResponse resp = connector.forward(call("createPet", Map.of("name", "Rex")));

        mockServer.verify();
        assertThat(resp.getHttpStatus()).isEqualTo(200);
    }

    @Test
    void upstream4xx_mapsToMcpError() {
        mockServer.expect(requestTo("http://api.test/pets/999"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.NOT_FOUND)
                        .body("{\"error\":\"no such pet\"}"));

        McpResponse resp = connector.forward(call("getPetById", Map.of("petId", 999)));

        assertThat(resp.getHttpStatus()).isEqualTo(404);
        assertThat(resp.getErrorCode()).isEqualTo("rest_bridge_upstream_error");
    }

    /** A redirect was returned as a successful call with an empty result. */
    @Test
    void aRedirectIsAFailedCall_notAnEmptySuccess() {
        mockServer.expect(requestTo("http://api.test/pets/1"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.FOUND)
                        .location(java.net.URI.create("http://169.254.169.254/latest")));

        McpResponse resp = connector.forward(call("getPetById", Map.of("petId", 1)));

        assertThat(resp.getHttpStatus()).isEqualTo(502);
        assertThat(resp.getErrorCode()).isEqualTo("mcp_upstream_redirect");
        assertThat(String.valueOf(resp.getBody())).doesNotContain("169.254.169.254");
    }

    /** The synthesis cache is keyed by spec text; many spec edits must not grow it without limit. */
    @Test
    void theSynthesisCacheStaysBoundedAsTheSpecChanges() {
        for (int i = 0; i < RestBridgeUpstreamConnector.MAX_CACHED_SPECS + 10; i++) {
            String spec = SPEC.replace("version: 1.0.0", "version: 1.0." + i);
            McpServer edited = McpServer.builder().serverId("petapi").transport(McpTransport.REST_BRIDGE)
                    .url("http://api.test").openApiSpec(spec).build();
            connector.forward(McpRequest.builder().operation("tools/list").resolvedServer(edited).build());
        }

        assertThat(connector.cachedSpecCount()).isLessThanOrEqualTo(RestBridgeUpstreamConnector.MAX_CACHED_SPECS);
    }

    @Test
    void unknownTool_mapsToMcpError() {
        McpResponse resp = connector.forward(call("noSuchTool", Map.of()));

        assertThat(resp.getHttpStatus()).isEqualTo(404);
        assertThat(resp.getErrorCode()).isEqualTo("rest_bridge_tool_not_found");
    }

    /** A failed call's message holds the URL, and the URL holds the arguments. Only the caller gets it. */
    @Test
    void aTransportFailureQuotingTheUrlIsNotKeptInTheAuditRecord() {
        mockServer.expect(requestTo("http://api.test/pets/987654321?verbose=true"))
                .andRespond(request -> { throw new java.io.IOException("connection reset"); });

        McpResponse resp = connector.forward(call("getPetById", Map.of("petId", 987654321, "verbose", true)));

        assertThat(resp.getHttpStatus()).isEqualTo(502);
        assertThat(resp.getErrorCode()).isEqualTo("rest_bridge_error");
        assertThat(resp.getErrorMessage()).contains("987654321");
        assertThat(resp.isErrorMessageQuotesContent()).isTrue();
    }
}
