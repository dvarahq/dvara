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
package com.dvarahq.a2a.core.streaming;

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aPeerProtocol;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A streamed hop to a peer whose card chose HTTP+JSON: {@code POST /message:stream} or
 * {@code POST /tasks/{id}:subscribe} with the bare 1.0 request (A2A v1.0.1 § 11.7), each bare event read strictly at
 * 1.0 into the one form the guards read, and a {@code google.rpc.Status} refusal kept for the caller.
 */
class A2aStreamingConnectorRestTest {

    private HttpServer server;
    private final AtomicReference<String> path = new AtomicReference<>();
    private final AtomicReference<String> body = new AtomicReference<>();
    private final AtomicReference<String> contentType = new AtomicReference<>();
    private final AtomicReference<String> version = new AtomicReference<>();
    private volatile int status = 200;
    private volatile String answerType = "text/event-stream";
    private volatile String answer = "";

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            path.set(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            version.set(exchange.getRequestHeaders().getFirst("A2A-Version"));
            byte[] reply = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", answerType);
            exchange.sendResponseHeaders(status, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private List<String> open(String operation, Map<String, Object> params) {
        A2aAgent agent = A2aAgent.builder().agentId("researcher")
                .endpointUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/a2a/").build();
        agent.setPeerProtocol(new A2aPeerProtocol("1.0", A2aPeerProtocol.HTTP_JSON, null,
                A2aPeerProtocol.Source.INTERFACES, null));
        Iterator<A2aStreamEvent> events = new A2aStreamingConnector(new A2aStreamingProperties(),
                com.dvarahq.gateway.core.a2a.A2aEndpointTransport.plaintextAllowed(), null,
                com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.loopbackAllowedForTests())
                .openStream(A2aRequest.builder().resolvedAgent(agent).traceId("trace-1").operation(operation)
                        .params(params).build());
        last = events;
        List<String> data = new ArrayList<>();
        events.forEachRemaining(e -> data.add(e.data()));
        return data;
    }

    private Iterator<A2aStreamEvent> last;

    private static Map<String, Object> message() {
        return Map.of("message", Map.of("kind", "message", "messageId", "m1", "role", "user",
                "parts", List.of(Map.of("kind", "text", "text", "hi"))));
    }

    @Test
    void sendStreamingMessageIsPostMessageStream_andEachBareEventIsReadAt10() {
        answer = """
                data: {"task":{"id":"t1","contextId":"c1","status":{"state":"TASK_STATE_WORKING"}}}

                data: {"statusUpdate":{"taskId":"t1","contextId":"c1","status":{"state":"TASK_STATE_COMPLETED"}}}

                """;

        List<String> events = open("message/stream", message());

        assertThat(path.get()).isEqualTo("POST /a2a/message:stream");
        assertThat(contentType.get()).startsWith("application/a2a+json");
        assertThat(version.get()).isEqualTo("1.0");
        assertThat(body.get()).doesNotContain("jsonrpc").contains("\"role\":\"ROLE_USER\"");
        assertThat(events).hasSize(2);
        // in the JSON-RPC envelope every guard reads, in the internal (0.3) form
        assertThat(events.get(0)).contains("\"jsonrpc\":\"2.0\"").contains("\"id\":\"trace-1\"")
                .contains("\"kind\":\"task\"").contains("\"state\":\"working\"");
        assertThat(events.get(1)).contains("\"kind\":\"status-update\"").contains("\"state\":\"completed\"");
    }

    @Test
    void subscribeToTaskIsPostTasksIdSubscribe() {
        answer = "data: {\"task\":{\"id\":\"t 1\",\"contextId\":\"c1\",\"status\":{\"state\":\"TASK_STATE_WORKING\"}}}\n\n";

        List<String> events = open("tasks/resubscribe", Map.of("id", "t 1"));

        assertThat(path.get()).isEqualTo("POST /a2a/tasks/t%201:subscribe");
        assertThat(body.get()).isEqualTo("{}");
        assertThat(events).singleElement().asString().contains("\"kind\":\"task\"");
    }

    /** Fail closed: an event the strict 1.0 reader does not know ends the stream as the peer's failure. */
    @Test
    void anEventTheStrictReaderDoesNotKnowEndsTheStream() {
        answer = "data: {\"kind\":\"task\",\"id\":\"t1\",\"status\":{\"state\":\"working\"}}\n\n";

        List<String> events = open("message/stream", message());

        assertThat(events).singleElement().asString().contains("a2a_upstream_invalid_response");
        assertThat(A2aUpstreamOutcome.of(last)).isEqualTo("A2A_UPSTREAM_INVALID_RESPONSE");
    }

    /** § 11.6: a refused stream is an error status with a google.rpc.Status; its A2A reason is kept, its text is not. */
    @Test
    void aGoogleRpcStatusEndsTheStream_keepingTheA2aReason() {
        status = 400;
        answerType = "application/a2a+json";
        answer = """
                {"error":{"code":400,"status":"FAILED_PRECONDITION","message":"task t1 is done, secret detail",
                 "details":[{"@type":"type.googleapis.com/google.rpc.ErrorInfo","reason":"UNSUPPORTED_OPERATION",
                 "domain":"a2a-protocol.org","metadata":{"internal":"x"}}]}}""";

        List<String> events = open("tasks/resubscribe", Map.of("id", "t1"));

        assertThat(last).isInstanceOf(A2aStreamingConnector.UpstreamFailure.class);
        assertThat(((A2aStreamingConnector.UpstreamFailure) last).errorCode()).isEqualTo("A2A_UPSTREAM_ERROR");
        assertThat(events).singleElement().asString()
                .contains("\"upstream\"").contains("UNSUPPORTED_OPERATION").contains("\"code\":400")
                .doesNotContain("secret detail").doesNotContain("internal");
    }

    @Test
    void aStatusThatRefusesTheVersionIsAVersionRefusal() {
        status = 400;
        answerType = "application/a2a+json";
        answer = """
                {"error":{"code":400,"details":[{"@type":"type.googleapis.com/google.rpc.ErrorInfo",
                 "reason":"VERSION_NOT_SUPPORTED","domain":"a2a-protocol.org"}]}}""";

        open("message/stream", message());

        assertThat(((A2aStreamingConnector.UpstreamFailure) last).errorCode())
                .isEqualTo("A2A_PEER_VERSION_NOT_SUPPORTED");
    }
}
