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

import com.dvarahq.a2a.core.A2aMethods.Method;
import com.dvarahq.a2a.core.wire.A2aWireException;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aAuthScheme;
import com.dvarahq.gateway.core.a2a.A2aPeerProtocol;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.HttpMethod.DELETE;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withNoContent;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * The HTTP+JSON binding toward a peer (A2A v1.0.1 § 11): each operation's route, and a hop over it end to end
 * through the connector, with the same headers, the strict 1.0 reading of the answer, and a {@code google.rpc.Status}
 * error kept for the caller.
 */
class A2aRestBindingTest {

    private static final String BASE = "https://peer.example.com/a2a";
    private static final org.springframework.http.MediaType A2A_JSON =
            org.springframework.http.MediaType.parseMediaType("application/a2a+json");
    private static final String TASK = """
            {"id":"t1","contextId":"c1","status":{"state":"TASK_STATE_COMPLETED"}}""";

    // ------------------------------------------------------------------ routes

    @Test
    void eachOperationHasItsRoute_thePathFieldsLeaveTheRequest_andTheRestIsABodyOrAQuery() {
        assertThat(A2aRestBinding.call(Method.SEND_MESSAGE, Map.of("message", Map.of(), "tenant", "west")))
                .isEqualTo(new A2aRestBinding.Call("POST", "/message:send", Map.of(),
                        Map.of("message", Map.of(), "tenant", "west")));
        assertThat(A2aRestBinding.call(Method.SEND_STREAMING_MESSAGE, Map.of("message", Map.of())).path())
                .isEqualTo("/message:stream");

        var get = A2aRestBinding.call(Method.GET_TASK, Map.of("id", "t1", "historyLength", 2, "tenant", "west"));
        assertThat(get.httpMethod()).isEqualTo("GET");
        assertThat(get.path()).isEqualTo("/tasks/t1");
        assertThat(get.query()).isEqualTo(Map.of("historyLength", "2", "tenant", "west"));
        assertThat(get.body()).isNull();

        var list = A2aRestBinding.call(Method.LIST_TASKS, Map.of("pageSize", 50, "status", "TASK_STATE_WORKING",
                "includeArtifacts", true));
        assertThat(list.path()).isEqualTo("/tasks");
        assertThat(list.query()).containsEntry("pageSize", "50").containsEntry("status", "TASK_STATE_WORKING")
                .containsEntry("includeArtifacts", "true");

        var cancel = A2aRestBinding.call(Method.CANCEL_TASK, Map.of("id", "t1", "metadata", Map.of("why", "done")));
        assertThat(cancel).isEqualTo(new A2aRestBinding.Call("POST", "/tasks/t1:cancel", Map.of(),
                Map.of("metadata", Map.of("why", "done"))));
        assertThat(A2aRestBinding.call(Method.SUBSCRIBE_TO_TASK, Map.of("id", "t1")))
                .isEqualTo(new A2aRestBinding.Call("POST", "/tasks/t1:subscribe", Map.of(), Map.of()));

        var create = A2aRestBinding.call(Method.CREATE_PUSH_CONFIG, Map.of("taskId", "t1", "url", "https://h/x"));
        assertThat(create).isEqualTo(new A2aRestBinding.Call("POST", "/tasks/t1/pushNotificationConfigs", Map.of(),
                Map.of("url", "https://h/x")));
        assertThat(A2aRestBinding.call(Method.GET_PUSH_CONFIG, Map.of("taskId", "t1", "id", "p1")))
                .isEqualTo(new A2aRestBinding.Call("GET", "/tasks/t1/pushNotificationConfigs/p1", Map.of(), null));
        assertThat(A2aRestBinding.call(Method.LIST_PUSH_CONFIGS, Map.of("taskId", "t1", "pageSize", 5)))
                .isEqualTo(new A2aRestBinding.Call("GET", "/tasks/t1/pushNotificationConfigs",
                        Map.of("pageSize", "5"), null));
        assertThat(A2aRestBinding.call(Method.DELETE_PUSH_CONFIG, Map.of("taskId", "t1", "id", "p1")))
                .isEqualTo(new A2aRestBinding.Call("DELETE", "/tasks/t1/pushNotificationConfigs/p1", Map.of(), null));
        assertThat(A2aRestBinding.call(Method.GET_EXTENDED_AGENT_CARD, Map.of()).path()).isEqualTo("/extendedAgentCard");
    }

    /** A task id cannot add a path segment, an operation suffix or a query parameter of its own. */
    @Test
    void pathAndQueryValuesAreEncoded_underTheRegisteredEndpoint() {
        var call = A2aRestBinding.call(Method.GET_TASK, Map.of("id", "a/b:cancel?x=1", "tenant", "w e&st"));
        assertThat(call.uri(BASE + "/").toString())
                .isEqualTo(BASE + "/tasks/a%2Fb%3Acancel%3Fx%3D1?tenant=w%20e%26st");
        assertThat(A2aRestBinding.call(Method.LIST_TASKS, Map.of()).uri(BASE + "?k=v").toString())
                .isEqualTo(BASE + "/tasks?k=v");
    }

    @Test
    void aQueryCannotCarryAnObject_soItIsRefused_neverDropped() {
        assertThatThrownBy(() -> A2aRestBinding.call(Method.GET_TASK, Map.of("id", "t1", "extra", Map.of("a", 1))))
                .isInstanceOf(A2aWireException.class)
                .satisfies(e -> assertThat(((A2aWireException) e).kind()).isEqualTo(A2aWireException.Kind.UNTRANSLATABLE))
                .hasMessageContaining("params.extra");
        assertThatThrownBy(() -> A2aRestBinding.call(Method.GET_TASK, Map.of()))
                .isInstanceOf(A2aWireException.class).hasMessageContaining("params.id");
    }

    // ------------------------------------------------------------------ the connector

    private static A2aAgent restAgent(String tenant) {
        A2aAgent agent = A2aAgent.builder().agentId("researcher").endpointUrl(BASE)
                .authScheme(A2aAuthScheme.HTTP).authMode(A2aAuthMode.STORED).build();
        agent.setPeerProtocol(new A2aPeerProtocol("1.0", A2aPeerProtocol.HTTP_JSON, tenant,
                A2aPeerProtocol.Source.INTERFACES, null));
        return agent;
    }

    private static A2aRequest hop(A2aAgent agent, String operation, Map<String, Object> params) {
        return A2aRequest.builder().targetAgentId("researcher").workspaceId("w1").traceId("trace-1")
                .operation(operation).params(params).resolvedAgent(agent).resolvedCredential("peer-token").build();
    }

    private record Stub(MockRestServiceServer server, A2aUpstreamConnector connector) {
    }

    private static Stub stub() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        return new Stub(server, new A2aUpstreamConnector(builder.build()));
    }

    /** SendMessage is POST /message:send with the 1.0 body, the binding's type, and every header a JSON-RPC hop has. */
    @Test
    void sendMessageIsPostMessageSend_withTheSameHeaders_andTheBareAnswerIsReadAt10() {
        Stub s = stub();
        s.server().expect(requestTo(BASE + "/message:send"))
                .andExpect(method(POST))
                .andExpect(header("Content-Type", "application/a2a+json"))
                .andExpect(header("A2A-Version", "1.0"))
                .andExpect(header("Authorization", "Bearer peer-token"))
                .andExpect(header("X-Trace-Id", "trace-1"))
                .andExpect(jsonPath("$.jsonrpc").doesNotExist())
                .andExpect(jsonPath("$.message.role").value("ROLE_USER"))
                .andExpect(jsonPath("$.message.parts[0].text").value("hi"))
                .andExpect(jsonPath("$.tenant").value("west"))
                .andRespond(withSuccess("{\"message\":{\"messageId\":\"r1\",\"role\":\"ROLE_AGENT\","
                        + "\"parts\":[{\"text\":\"done\"}]}}", A2A_JSON));

        A2aResponse response = s.connector().filter(hop(restAgent("west"), "message/send", Map.of("message",
                Map.of("kind", "message", "messageId", "m1", "role", "user",
                        "parts", List.of(Map.of("kind", "text", "text", "hi"))))), null);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(response.getErrorCode()).isNull();
        // the internal (0.3) form governance reads
        assertThat(response.getBody()).containsEntry("kind", "message").containsEntry("role", "agent");
        s.server().verify();
    }

    @Test
    void getTaskIsAGet_withNoBodyAndNoContentType_itsFieldsInTheQuery() {
        Stub s = stub();
        s.server().expect(requestTo(BASE + "/tasks/t1?tenant=west&historyLength=2"))
                .andExpect(method(GET))
                .andExpect(headerDoesNotExist("Content-Type"))
                .andExpect(content().string(""))
                .andExpect(header("A2A-Version", "1.0"))
                .andRespond(withSuccess(TASK, A2A_JSON));

        A2aResponse response = s.connector().filter(hop(restAgent("west"), "tasks/get",
                Map.of("id", "t1", "historyLength", 2)), null);

        assertThat(response.getHttpStatus()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("id", "t1");
        assertThat(response.getBody().get("status")).isEqualTo(Map.of("state", "completed"));
        s.server().verify();
    }

    @Test
    void listCancelAndEveryPushConfigOperationTakeTheirRoutes() {
        Stub s = stub();
        s.server().expect(requestTo(BASE + "/tasks?status=TASK_STATE_WORKING&pageSize=5&pageToken=p"))
                .andExpect(method(GET))
                .andRespond(withSuccess("{\"tasks\":[" + TASK + "],\"nextPageToken\":\"\"}", A2A_JSON));
        s.server().expect(requestTo(BASE + "/tasks/t1:cancel")).andExpect(method(POST))
                .andExpect(content().json("{}", org.springframework.test.json.JsonCompareMode.STRICT))
                .andRespond(withSuccess(TASK, A2A_JSON));
        s.server().expect(requestTo(BASE + "/tasks/t1/pushNotificationConfigs")).andExpect(method(POST))
                .andExpect(jsonPath("$.taskId").doesNotExist())
                .andExpect(jsonPath("$.url").value("https://hooks.example.com/x"))
                .andRespond(withSuccess("{\"taskId\":\"t1\",\"id\":\"p1\",\"url\":\"https://hooks.example.com/x\"}",
                        A2A_JSON));
        s.server().expect(requestTo(BASE + "/tasks/t1/pushNotificationConfigs/p1")).andExpect(method(GET))
                .andRespond(withSuccess("{\"taskId\":\"t1\",\"id\":\"p1\",\"url\":\"https://hooks.example.com/x\"}",
                        A2A_JSON));
        s.server().expect(requestTo(BASE + "/tasks/t1/pushNotificationConfigs")).andExpect(method(GET))
                .andRespond(withSuccess("{\"configs\":[]}", A2A_JSON));
        s.server().expect(requestTo(BASE + "/tasks/t1/pushNotificationConfigs/p1")).andExpect(method(DELETE))
                .andRespond(withNoContent());
        A2aAgent agent = restAgent(null);

        assertThat(s.connector().filter(hop(agent, "tasks/list", Map.of("pageSize", 5, "pageToken", "p",
                "status", "working")), null).getHttpStatus()).isEqualTo(200);
        assertThat(s.connector().filter(hop(agent, "tasks/cancel", Map.of("id", "t1")), null).getHttpStatus())
                .isEqualTo(200);
        assertThat(s.connector().filter(hop(agent, "tasks/pushNotificationConfig/set", Map.of("taskId", "t1",
                "pushNotificationConfig", Map.of("url", "https://hooks.example.com/x"))), null).getHttpStatus())
                .isEqualTo(200);
        assertThat(s.connector().filter(hop(agent, "tasks/pushNotificationConfig/get", Map.of("id", "t1",
                "pushNotificationConfigId", "p1")), null).getHttpStatus()).isEqualTo(200);
        assertThat(s.connector().filter(hop(agent, "tasks/pushNotificationConfig/list", Map.of("id", "t1")), null)
                .getBody()).containsEntry("configs", List.of());
        A2aResponse deleted = s.connector().filter(hop(agent, "tasks/pushNotificationConfig/delete",
                Map.of("id", "t1", "pushNotificationConfigId", "p1")), null);
        assertThat(deleted.getHttpStatus()).as("an empty 204 is the delete's empty answer").isEqualTo(200);
        assertThat(deleted.getBody()).isEmpty();
        s.server().verify();
    }

    /** § 11.6: the peer's google.rpc.Status is kept for the caller, its reason intact; its text is not the result. */
    @Test
    void aGoogleRpcStatusIsAFailedHop_keepingTheA2aReason() {
        Stub s = stub();
        s.server().expect(requestTo(BASE + "/tasks/gone"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND).contentType(A2A_JSON).body("""
                        {"error":{"code":404,"status":"NOT_FOUND","message":"no such task","details":[
                          {"@type":"type.googleapis.com/google.rpc.ErrorInfo","reason":"TASK_NOT_FOUND",
                           "domain":"a2a-protocol.org"}]}}"""));

        A2aResponse response = s.connector().filter(hop(restAgent(null), "tasks/get", Map.of("id", "gone")), null);

        assertThat(response.getHttpStatus()).isEqualTo(404);
        assertThat(response.getErrorCode()).isEqualTo("A2A_UPSTREAM_ERROR");
        assertThat(com.dvarahq.a2a.core.A2aRpcErrors.peerError("1.0", response.getUpstreamError(),
                response.getErrorCode(), response.getErrorMessage(), "t").get("code")).isEqualTo(-32001);
        s.server().verify();
    }

    @Test
    void aStatusThatRefusesTheVersionIsAVersionRefusal() {
        Stub s = stub();
        s.server().expect(requestTo(BASE + "/message:send"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(A2A_JSON).body("""
                        {"error":{"code":400,"status":"FAILED_PRECONDITION","message":"no","details":[
                          {"@type":"type.googleapis.com/google.rpc.ErrorInfo","reason":"VERSION_NOT_SUPPORTED",
                           "domain":"a2a-protocol.org"}]}}"""));

        A2aResponse response = s.connector().filter(hop(restAgent(null), "message/send", Map.of("message",
                Map.of("kind", "message", "messageId", "m1", "role", "user",
                        "parts", List.of(Map.of("kind", "text", "text", "hi"))))), null);

        assertThat(response.getErrorCode()).isEqualTo("A2A_PEER_VERSION_NOT_SUPPORTED");
        s.server().verify();
    }

    /** Fail closed: a 2xx REST answer is read strictly at 1.0. An envelope, or an error object, is not an answer. */
    @Test
    void aRestAnswerTheStrictCodecCannotReadIsAFailedHop_neverForwarded() {
        Stub s = stub();
        s.server().expect(requestTo(BASE + "/tasks/t1"))
                .andRespond(withSuccess("{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":" + TASK + "}", A2A_JSON));
        s.server().expect(requestTo(BASE + "/tasks/t1"))
                .andRespond(withSuccess("{\"error\":{\"code\":404,\"message\":\"x\"}}", A2A_JSON));

        for (int i = 0; i < 2; i++) {
            A2aResponse response = s.connector().filter(hop(restAgent(null), "tasks/get", Map.of("id", "t1")), null);
            assertThat(response.getHttpStatus()).isEqualTo(502);
            assertThat(response.getErrorCode()).isEqualTo("A2A_UPSTREAM_INVALID_RESPONSE");
        }
        s.server().verify();
    }

    /** A JSON-RPC peer still gets the envelope at the endpoint itself: the choice, not the code, decides. */
    @Test
    void aJsonRpcPeerIsUnchanged() {
        Stub s = stub();
        s.server().expect(requestTo(BASE)).andExpect(method(POST))
                .andExpect(jsonPath("$.method").value("GetTask"))
                .andRespond(withSuccess("{\"jsonrpc\":\"2.0\",\"id\":\"trace-1\",\"result\":" + TASK + "}",
                        org.springframework.http.MediaType.APPLICATION_JSON));
        A2aAgent agent = restAgent(null);
        agent.setPeerProtocol(new A2aPeerProtocol("1.0", A2aPeerProtocol.JSONRPC, null,
                A2aPeerProtocol.Source.INTERFACES, null));

        assertThat(s.connector().filter(hop(agent, "tasks/get", Map.of("id", "t1")), null).getHttpStatus())
                .isEqualTo(200);
        s.server().verify();
    }
}
