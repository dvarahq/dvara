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
package com.dvarahq.a2a.core.upstream;

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aAuthScheme;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpStatus.FOUND;
import static org.springframework.http.HttpStatus.PERMANENT_REDIRECT;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.http.MediaType.APPLICATION_JSON;

class A2aUpstreamConnectorTest {

    private A2aRequest hopTo(A2aAgent agent, String credential) {
        return A2aRequest.builder()
                .targetAgentId("researcher").workspaceId("t1").traceId("trace-1")
                .operation("message/send")
                .params(Map.of("message", Map.of("kind", "message", "messageId", "m1", "role", "user",
                        "parts", java.util.List.of(Map.of("kind", "text", "text", "hi")))))
                .resolvedAgent(agent).resolvedCredential(credential).build();
    }

    private static A2aAgent agent() {
        return A2aAgent.builder().agentId("researcher")
                .endpointUrl("https://peer.example.com/a2a")
                .authScheme(A2aAuthScheme.HTTP).authMode(A2aAuthMode.STORED).build();
    }

    @Test
    void forwardsJsonRpc_withBearerAuth_andReturnsPeerResult() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        A2aUpstreamConnector connector = new A2aUpstreamConnector(builder.build());

        server.expect(requestTo("https://peer.example.com/a2a"))
                .andExpect(method(POST))
                .andExpect(header("Authorization", "Bearer peer-token"))
                .andExpect(header("X-Trace-Id", "trace-1"))
                // Every hop names the A2A version chosen for the peer.
                .andExpect(header("A2A-Version", "0.3"))
                .andRespond(withSuccess(
                        "{\"jsonrpc\":\"2.0\",\"id\":\"trace-1\",\"result\":{\"status\":\"done\"}}",
                        APPLICATION_JSON));

        A2aResponse response = connector.filter(hopTo(agent(), "peer-token"), null);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        // Q3-03-2 — the peer's result is the hop's result, not the peer's whole envelope.
        assertThat(response.getBody()).containsEntry("status", "done").doesNotContainKeys("jsonrpc", "id", "result");
        server.verify();
    }

    /**
     * The hop sends the version chosen from the peer's Agent Card, and the chosen interface's tenant (§8.3.2
     * rule 4), not the 0.3 every hop used to send.
     */
    @Test
    void theHopSendsTheVersionAndTenantChosenFromTheCard() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://peer.example.com/a2a"))
                .andExpect(header("A2A-Version", "1.0"))
                .andExpect(header("Content-Type", "application/json"))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers
                        .jsonPath("$.params.tenant").value("west"))
                // A 1.0 peer answers a SendMessageResponse, the message in its wrapper
                .andRespond(withSuccess("{\"jsonrpc\":\"2.0\",\"id\":\"trace-1\",\"result\":{\"message\":"
                        + "{\"messageId\":\"r1\",\"role\":\"ROLE_AGENT\",\"parts\":[{\"text\":\"done\"}]}}}",
                        APPLICATION_JSON));
        A2aAgent agent = agent();
        agent.setPeerProtocol(new com.dvarahq.gateway.core.a2a.A2aPeerProtocol("1.0", "JSONRPC", "west",
                com.dvarahq.gateway.core.a2a.A2aPeerProtocol.Source.INTERFACES, null));

        A2aResponse response = new A2aUpstreamConnector(builder.build()).filter(hopTo(agent, "peer-token"), null);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        server.verify();
    }

    /**
     * Every unary operation reaches the peer under its name at the peer's version: the 1.0 name to a peer
     * whose card chose 1.0, the 0.3 name otherwise. Before, a 1.0 peer was sent the 0.3 name and failed to dispatch it.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "message/send, 1.0, SendMessage", "message/send, 0.3, message/send",
            "tasks/get, 1.0, GetTask", "tasks/get, 0.3, tasks/get",
            "tasks/list, 1.0, ListTasks", "tasks/list, 0.3, tasks/list",
            "tasks/cancel, 1.0, CancelTask", "tasks/cancel, 0.3, tasks/cancel",
            "tasks/pushNotificationConfig/set, 1.0, CreateTaskPushNotificationConfig",
            "tasks/pushNotificationConfig/set, 0.3, tasks/pushNotificationConfig/set",
            "tasks/pushNotificationConfig/get, 1.0, GetTaskPushNotificationConfig",
            "tasks/pushNotificationConfig/get, 0.3, tasks/pushNotificationConfig/get",
            "tasks/pushNotificationConfig/list, 1.0, ListTaskPushNotificationConfigs",
            "tasks/pushNotificationConfig/list, 0.3, tasks/pushNotificationConfig/list",
            "tasks/pushNotificationConfig/delete, 1.0, DeleteTaskPushNotificationConfig",
            "tasks/pushNotificationConfig/delete, 0.3, tasks/pushNotificationConfig/delete"})
    void theHopSendsTheMethodsNameAtThePeersVersion(String operation, String peerVersion, String sent) {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://peer.example.com/a2a"))
                .andExpect(header("A2A-Version", peerVersion))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers
                        .jsonPath("$.method").value(sent))
                // Each method's answer in the peer's version's shape
                .andRespond(withSuccess("{\"jsonrpc\":\"2.0\",\"id\":\"trace-1\",\"result\":"
                        + answerAt(operation, peerVersion) + "}", APPLICATION_JSON));
        A2aAgent agent = agent();
        agent.setPeerProtocol(new com.dvarahq.gateway.core.a2a.A2aPeerProtocol(peerVersion, "JSONRPC", null,
                com.dvarahq.gateway.core.a2a.A2aPeerProtocol.Source.INTERFACES, null));
        A2aRequest hop = hopTo(agent, "peer-token");
        hop.setOperation(operation);
        hop.setParams(paramsFor(operation));

        A2aResponse response = new A2aUpstreamConnector(builder.build()).filter(hop, null);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        server.verify();
    }

    /** A 0.3 caller's params for each operation (the internal form). */
    private static Map<String, Object> paramsFor(String operation) {
        return switch (operation) {
            case "message/send" -> Map.of("message", Map.of("kind", "message", "messageId", "m1", "role", "user",
                    "parts", java.util.List.of(Map.of("kind", "text", "text", "hi"))));
            case "tasks/get", "tasks/cancel" -> Map.of("id", "t1");
            case "tasks/list" -> Map.of();
            case "tasks/pushNotificationConfig/set" -> Map.of("taskId", "t1",
                    "pushNotificationConfig", Map.of("url", "https://hooks.example/a2a"));
            case "tasks/pushNotificationConfig/list" -> Map.of("id", "t1");
            default -> Map.of("id", "t1", "pushNotificationConfigId", "c1");
        };
    }

    /** Each operation's answer in the shape of the peer's version. */
    private static String answerAt(String operation, String version) {
        boolean v1 = "1.0".equals(version);
        return switch (operation) {
            case "message/send" -> v1 ? "{\"task\":{\"id\":\"t1\",\"status\":{\"state\":\"TASK_STATE_COMPLETED\"}}}"
                    : "{\"kind\":\"task\",\"id\":\"t1\",\"status\":{\"state\":\"completed\"}}";
            case "tasks/get", "tasks/cancel" -> v1 ? "{\"id\":\"t1\",\"status\":{\"state\":\"TASK_STATE_COMPLETED\"}}"
                    : "{\"kind\":\"task\",\"id\":\"t1\",\"status\":{\"state\":\"completed\"}}";
            case "tasks/list" -> v1 ? "{\"tasks\":[],\"nextPageToken\":\"\"}" : "{\"tasks\":[]}";
            case "tasks/pushNotificationConfig/set", "tasks/pushNotificationConfig/get" -> v1
                    ? "{\"taskId\":\"t1\",\"id\":\"c1\",\"url\":\"https://hooks.example/a2a\"}"
                    : "{\"taskId\":\"t1\",\"pushNotificationConfig\":{\"id\":\"c1\",\"url\":\"https://hooks.example/a2a\"}}";
            case "tasks/pushNotificationConfig/list" -> v1 ? "{\"configs\":[],\"nextPageToken\":\"\"}" : "[]";
            default -> v1 ? "{}" : "null";
        };
    }

    /** Q3-03-2 — a peer's JSON-RPC error is an error, not a successful result holding one. */
    @Test
    void aPeerJsonRpcErrorIsAFailedHop() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        A2aUpstreamConnector connector = new A2aUpstreamConnector(builder.build());
        server.expect(requestTo("https://peer.example.com/a2a"))
                .andRespond(withSuccess(
                        "{\"jsonrpc\":\"2.0\",\"id\":\"trace-1\",\"error\":{\"code\":-32602,\"message\":\"bad params\"}}",
                        APPLICATION_JSON));

        A2aResponse response = connector.filter(hopTo(agent(), "peer-token"), null);

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("A2A_UPSTREAM_ERROR");
        assertThat(response.getErrorMessage()).contains("bad params");
    }

    /**
     * Stack finding: a drained agent runtime refuses a run with 503 and a problem document (code
     * RUNTIME_DRAINING), or, on its A2A front, a JSON-RPC error with data.code. Either way the caller's error and the
     * hop's record keep the peer's code and message instead of a bare A2A_UPSTREAM_ERROR.
     */
    @Test
    void aDrainedRuntimesRefusalKeepsItsCodeAndMessage() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        A2aUpstreamConnector connector = new A2aUpstreamConnector(builder.build());
        server.expect(requestTo("https://peer.example.com/a2a"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE)
                        .contentType(org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON)
                        .body("{\"type\":\"urn:dvaraos:problem:runtime-draining\",\"title\":\"Service Unavailable\","
                                + "\"status\":503,\"detail\":\"This runtime is draining; try another.\","
                                + "\"code\":\"RUNTIME_DRAINING\"}"));

        A2aResponse response = connector.filter(hopTo(agent(), "peer-token"), null);

        assertThat(response.getHttpStatus()).isEqualTo(503);
        assertThat(response.getErrorCode()).isEqualTo("A2A_UPSTREAM_ERROR");
        assertThat(response.getErrorMessage()).isEqualTo(
                "Upstream agent returned 503 RUNTIME_DRAINING: This runtime is draining; try another.");
        Map<String, Object> error = com.dvarahq.a2a.core.A2aRpcErrors.peerError(
                com.dvarahq.a2a.core.A2aProtocolVersions.V1_0, response.getUpstreamError(), "A2A_UPSTREAM_ERROR",
                response.getErrorMessage(), "trace-1");
        assertThat(String.valueOf(error)).contains("upstreamProblem=RUNTIME_DRAINING")
                .contains("upstreamMessage=This runtime is draining; try another.");

        RestClient.Builder front = RestClient.builder();
        MockRestServiceServer frontServer = MockRestServiceServer.bindTo(front).build();
        frontServer.expect(requestTo("https://peer.example.com/a2a")).andRespond(withSuccess(
                "{\"jsonrpc\":\"2.0\",\"id\":\"trace-1\",\"error\":{\"code\":-32004,\"message\":\"draining\","
                        + "\"data\":{\"code\":\"RUNTIME_DRAINING\"}}}", APPLICATION_JSON));
        A2aResponse rpc = new A2aUpstreamConnector(front.build()).filter(hopTo(agent(), "peer-token"), null);
        assertThat(rpc.getErrorMessage()).contains("RUNTIME_DRAINING: draining");
        assertThat(com.dvarahq.a2a.core.A2aRpcErrors.peerProblem(rpc.getUpstreamError())).isEqualTo("RUNTIME_DRAINING");
    }

    /** A peer's VersionNotSupportedError is its own outcome, naming the peer and the version it refused. */
    @Test
    void aPeerThatRefusesTheVersionInAJsonRpcErrorIsAVersionRefusal() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        A2aUpstreamConnector connector = new A2aUpstreamConnector(builder.build());
        server.expect(requestTo("https://peer.example.com/a2a"))
                .andRespond(withSuccess("{\"jsonrpc\":\"2.0\",\"id\":\"trace-1\",\"error\":{\"code\":-32009,"
                        + "\"message\":\"internal detail\"}}", APPLICATION_JSON));

        A2aResponse response = connector.filter(hopTo(agent(), "peer-token"), null);

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("A2A_PEER_VERSION_NOT_SUPPORTED");
        assertThat(response.getErrorMessage()).isEqualTo("Upstream agent 'researcher' does not support A2A version 0.3");
    }

    /** The same refusal in the HTTP status the spec gives it (400), as JSON-RPC or as a REST problem. */
    @Test
    void aPeerThatRefusesTheVersionWith400IsAVersionRefusal() {
        for (String body : List.of(
                "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32009,\"message\":\"no\"}}",
                "{\"type\":\"https://a2a-protocol.org/errors/version-not-supported\",\"status\":400,"
                        + "\"supportedVersions\":[\"1.0\"]}")) {
            RestClient.Builder builder = RestClient.builder();
            MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
            A2aUpstreamConnector connector = new A2aUpstreamConnector(builder.build());
            server.expect(requestTo("https://peer.example.com/a2a"))
                    .andRespond(withStatus(org.springframework.http.HttpStatus.BAD_REQUEST)
                            .contentType(APPLICATION_JSON).body(body));

            A2aResponse response = connector.filter(hopTo(agent(), "peer-token"), null);

            assertThat(response.getHttpStatus()).as(body).isEqualTo(502);
            assertThat(response.getErrorCode()).as(body).isEqualTo("A2A_PEER_VERSION_NOT_SUPPORTED");
        }
    }

    @Test
    void aPeerThatAnswersBareIsPassedThrough() {
        assertThat(A2aUpstreamConnector.unwrap(Map.of("kind", "message", "parts", java.util.List.of())))
                .containsEntry("kind", "message");
    }

    /** The connector marks the hop as reaching its peer, which is when the cap counts it. */
    @Test
    void reachingThePeerIsMarkedForTheCapCount() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        A2aUpstreamConnector connector = new A2aUpstreamConnector(builder.build());
        server.expect(requestTo("https://peer.example.com/a2a"))
                .andRespond(withSuccess("{\"jsonrpc\":\"2.0\",\"id\":\"trace-1\",\"result\":{}}", APPLICATION_JSON));
        var counted = new java.util.concurrent.atomic.AtomicBoolean();

        com.dvarahq.gateway.core.tier.GovernedCallAdmission.run(
                () -> connector.filter(hopTo(agent(), "peer-token"), null), () -> counted.set(true));

        assertThat(counted).isTrue();
    }

    @Test
    void upstream4xx_isSurfacedFailSoft_notThrown() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        A2aUpstreamConnector connector = new A2aUpstreamConnector(builder.build());

        server.expect(requestTo("https://peer.example.com/a2a"))
                .andRespond(withStatus(FORBIDDEN).contentType(APPLICATION_JSON)
                        .body("{\"error\":{\"message\":\"nope\"}}"));

        A2aResponse response = connector.filter(hopTo(agent(), "peer-token"), null);

        assertThat(response.getHttpStatus()).isEqualTo(403);
        assertThat(response.getErrorCode()).isEqualTo("A2A_UPSTREAM_ERROR");
    }

    /**
     * A peer that answers with a redirect never answered the hop. The redirect is not followed,
     * and the hop is a failure the caller and the hop record can see, not an empty success.
     */
    @Test
    void aPeerAnsweringARedirectIsAFailedHop_notAnEmptySuccess() {
        for (var status : java.util.List.of(FOUND, PERMANENT_REDIRECT)) {
            RestClient.Builder builder = RestClient.builder();
            MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
            A2aUpstreamConnector connector = new A2aUpstreamConnector(builder.build());
            server.expect(requestTo("https://peer.example.com/a2a"))
                    .andRespond(withStatus(status).header("Location", "http://169.254.169.254/latest/meta-data/"));

            A2aResponse response = connector.filter(hopTo(agent(), "peer-token"), null);

            assertThat(response.getHttpStatus()).as("status for %s", status).isEqualTo(502);
            assertThat(response.getErrorCode()).isEqualTo("A2A_UPSTREAM_REDIRECT");
            assertThat(response.getErrorMessage()).contains(String.valueOf(status.value()));
            assertThat(response.getBody()).doesNotContainKey("result");
            assertThat(String.valueOf(response.getBody()))
                    .contains("a2a_upstream_redirect")
                    .as("the redirect target is not handed to the caller").doesNotContain("169.254");
            server.verify();
        }
    }

    @Test
    void unresolvedAgent_failsClosed500() {
        A2aUpstreamConnector connector = new A2aUpstreamConnector(RestClient.create());
        A2aResponse response = connector.filter(A2aRequest.builder().build(), null);
        assertThat(response.getHttpStatus()).isEqualTo(500);
        assertThat(response.getErrorCode()).isEqualTo("A2A_AGENT_UNRESOLVED");
    }

    /** An empty message/send was forwarded as a hop and answered 200. */
    @Test
    void aSendWithoutAMessageIsRefusedBeforeThePeer() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        A2aUpstreamConnector connector = new A2aUpstreamConnector(builder.build());
        A2aRequest empty = A2aRequest.builder().targetAgentId("researcher").workspaceId("t1")
                .operation("message/send").params(Map.of()).resolvedAgent(agent()).build();

        var response = connector.filter(empty, r -> { throw new AssertionError("no further filter"); });

        assertThat(response.getHttpStatus()).isEqualTo(400);
        // Its params are what is wrong: invalid params (-32602), as the A2A 0.3 TCK checks.
        assertThat(response.getErrorCode()).isEqualTo("A2A_INVALID_PARAMS");
        server.verify();
    }

    /** An unreadable peer answer returned the library's text to the caller. */
    @Test
    void anUnreadablePeerAnswerIsDescribedWithoutTheLibraryText() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo(
                        "https://peer.example.com/a2a"))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators
                        .withSuccess("{\"jsonrpc\":\"2.0\",\"result\":{", org.springframework.http.MediaType.APPLICATION_JSON));
        A2aUpstreamConnector connector = new A2aUpstreamConnector(builder.build());

        var response = connector.filter(hopTo(agent(), null), r -> { throw new AssertionError("no further filter"); });

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorMessage()).isEqualTo("The upstream agent's answer could not be read");
    }

    // ---- the media types of a hop ----

    /** A 0.3 peer is reached over JSON-RPC: application/json out, and either JSON type accepted back. */
    @Test
    void aHopSendsApplicationJsonAndAcceptsBothJsonTypes() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://peer.example.com/a2a"))
                .andExpect(header("Content-Type", "application/json"))
                .andExpect(header("Accept", "application/json, application/a2a+json"))
                .andRespond(withSuccess("{\"jsonrpc\":\"2.0\",\"id\":\"trace-1\",\"result\":{\"status\":\"done\"}}",
                        org.springframework.http.MediaType.parseMediaType("application/a2a+json;charset=UTF-8")));

        A2aResponse response = new A2aUpstreamConnector(builder.build()).filter(hopTo(agent(), "peer-token"), null);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("status", "done");
        server.verify();
    }

    /** An answer that is not JSON is its own outcome, and names the type, cut and cleaned. */
    @Test
    void aPeerAnswerThatIsNotJsonIsAFailedHopNamingItsType() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://peer.example.com/a2a"))
                .andRespond(withSuccess("{\"jsonrpc\":\"2.0\",\"result\":{\"status\":\"done\"}}",
                        org.springframework.http.MediaType.TEXT_HTML));

        A2aResponse response = new A2aUpstreamConnector(builder.build()).filter(hopTo(agent(), "peer-token"), null);

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("A2A_UPSTREAM_CONTENT_TYPE");
        assertThat(response.getErrorMessage())
                .isEqualTo("Upstream agent answered text/html, not application/json or application/a2a+json");
        assertThat(response.getBody()).extractingByKey("error").asString().contains("a2a_upstream_content_type");
    }

    // ---- a configuration A2A v1.0 does not allow never reaches the peer ----

    @Test
    void aDeprecatedFlowOnTheRowIsRefusedBeforeTheCredentialLeaves() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();   // no request expected
        A2aUpstreamConnector connector = new A2aUpstreamConnector(builder.build());
        A2aAgent legacy = agent();
        legacy.setAuthScheme(A2aAuthScheme.OAUTH2);
        legacy.setOauthFlow(com.dvarahq.gateway.core.a2a.A2aOAuthFlow.PASSWORD);

        A2aResponse response = connector.filter(hopTo(legacy, "peer-token"), null);

        assertThat(response.getHttpStatus()).isEqualTo(502);
        assertThat(response.getErrorCode()).isEqualTo("A2A_AUTH_CONFIG_INVALID");
        assertThat(response.getErrorMessage()).contains("Password");
        server.verify();
    }

    @Test
    void aPeerRequiringPkceRefusesAStoredCredentialWithoutIt() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();   // no request expected
        A2aUpstreamConnector connector = new A2aUpstreamConnector(builder.build());
        A2aAgent strict = agent();
        strict.setAuthScheme(A2aAuthScheme.OAUTH2);
        strict.setOauthFlow(com.dvarahq.gateway.core.a2a.A2aOAuthFlow.AUTHORIZATION_CODE);
        strict.setAgentCard(Map.of("securitySchemes", Map.of("oauth", Map.of("oauth2SecurityScheme",
                Map.of("flows", Map.of("authorizationCode", Map.of("pkceRequired", true)))))));

        A2aResponse response = connector.filter(hopTo(strict, "peer-token"), null);

        assertThat(response.getErrorCode()).isEqualTo("A2A_AUTH_CONFIG_INVALID");
        server.verify();

        // The same peer, with the credential obtained under PKCE, is called.
        strict.setOauthPkce(true);
        RestClient.Builder b2 = RestClient.builder();
        MockRestServiceServer s2 = MockRestServiceServer.bindTo(b2).build();
        s2.expect(requestTo("https://peer.example.com/a2a"))
                .andExpect(header("Authorization", "Bearer peer-token"))
                .andRespond(withSuccess("{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"ok\":true}}", APPLICATION_JSON));
        assertThat(new A2aUpstreamConnector(b2.build()).filter(hopTo(strict, "peer-token"), null).getHttpStatus())
                .isEqualTo(200);
        s2.verify();
    }

    @Test
    void aDeviceCodeAgentIsCalledWithItsBearerToken() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        A2aAgent device = agent();
        device.setAuthScheme(A2aAuthScheme.OAUTH2);
        device.setOauthFlow(com.dvarahq.gateway.core.a2a.A2aOAuthFlow.DEVICE_CODE);
        server.expect(requestTo("https://peer.example.com/a2a"))
                .andExpect(header("Authorization", "Bearer device-token"))
                .andRespond(withSuccess("{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"ok\":true}}", APPLICATION_JSON));

        assertThat(new A2aUpstreamConnector(builder.build()).filter(hopTo(device, "device-token"), null).getHttpStatus())
                .isEqualTo(200);
        server.verify();
    }
}
