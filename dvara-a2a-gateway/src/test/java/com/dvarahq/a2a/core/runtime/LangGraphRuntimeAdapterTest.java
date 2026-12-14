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
package com.dvarahq.a2a.core.runtime;

import com.dvarahq.a2a.core.upstream.A2aRestBinding;
import com.dvarahq.a2a.core.wire.A2aWireException;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.runtime.A2aAgentRuntime;
import com.dvarahq.gateway.core.a2a.runtime.A2aRuntimeType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** How an A2A message becomes a LangGraph run, and a run's state becomes the A2A answer. */
class LangGraphRuntimeAdapterTest {

    private final LangGraphRuntimeAdapter adapter = new LangGraphRuntimeAdapter();
    private final A2aAgent agent = A2aAgent.builder().agentId("support").endpointUrl("https://lg.example")
            .runtime(A2aAgentRuntime.builder().type(A2aRuntimeType.LANGGRAPH).target("support-agent").build()).build();

    private static Map<String, Object> text(String text) {
        return new LinkedHashMap<>(Map.of("kind", "text", "text", text));
    }

    private static A2aRequest request(List<Map<String, Object>> parts, Map<String, Object> extra) {
        Map<String, Object> message = new LinkedHashMap<>(Map.of("role", "user", "parts", new ArrayList<>(parts)));
        message.putAll(extra);
        return A2aRequest.builder().operation("message/send")
                .params(new LinkedHashMap<>(Map.of("message", message))).build();
    }

    @Test
    void textPartsAreJoinedIntoOneUserMessage() {
        A2aRestBinding.Call call = adapter.send(request(List.of(text("first"), text("second")), Map.of()), agent);

        assertThat(call.httpMethod()).isEqualTo("POST");
        assertThat(call.path()).isEqualTo("/runs/wait");
        assertThat(call.uri("https://lg.example/").toString()).isEqualTo("https://lg.example/runs/wait");
        assertThat(call.body()).containsEntry("assistant_id", "support-agent")
                .containsEntry("input", Map.of("messages", List.of(Map.of("role", "user", "content", "first\n\nsecond"))))
                .doesNotContainKey("metadata");
    }

    @Test
    void contentTheRunCannotTakeIsRefusedNotDropped() {
        Map<String, Object> data = new LinkedHashMap<>(Map.of("kind", "data", "data", Map.of("a", 1)));

        assertThatThrownBy(() -> adapter.send(request(List.of(text("x"), data), Map.of()), agent))
                .isInstanceOf(A2aWireException.class)
                .satisfies(e -> assertThat(((A2aWireException) e).kind()).isEqualTo(A2aWireException.Kind.UNTRANSLATABLE));
        assertThatThrownBy(() -> adapter.send(request(List.of(text("x")), Map.of("taskId", "t-1")), agent))
                .isInstanceOf(A2aWireException.class).hasMessageContaining("not tasks");
        A2aRequest push = request(List.of(text("x")), Map.of());
        push.getParams().put("configuration", Map.of("pushNotificationConfig", Map.of("url", "https://cb")));
        assertThatThrownBy(() -> adapter.send(push, agent)).isInstanceOf(A2aWireException.class)
                .hasMessageContaining("push notifications");
    }

    @Test
    void aMessageWithNoTextIsInvalid() {
        assertThatThrownBy(() -> adapter.send(request(List.of(text("")), Map.of()), agent))
                .isInstanceOf(A2aWireException.class)
                .satisfies(e -> assertThat(((A2aWireException) e).kind()).isEqualTo(A2aWireException.Kind.INVALID));
    }

    @Test
    void theLastAiMessageIsTheAnswer_withItsBlocksKept() {
        Map<String, Object> state = Map.of("messages", List.of(
                Map.of("type", "ai", "content", "an earlier answer"),
                Map.of("type", "human", "content", "again"),
                Map.of("type", "ai", "content", List.of(
                        Map.of("type", "text", "text", "Here "), "you go",
                        Map.of("type", "tool_use", "name", "lookup", "input", Map.of("id", 7)),
                        Map.of("type", "text", "text", "Done.")))));

        Map<String, Object> answer = adapter.answer(request(List.of(text("x")), Map.of()), agent, state);

        assertThat(answer).containsEntry("kind", "message").containsEntry("role", "agent");
        assertThat((String) answer.get("messageId")).startsWith("dvara-");
        assertThat(answer.get("parts")).isEqualTo(List.of(
                Map.of("kind", "text", "text", "Here you go"),
                Map.of("kind", "data", "data", Map.of("type", "tool_use", "name", "lookup", "input", Map.of("id", 7))),
                Map.of("kind", "text", "text", "Done.")));
    }

    @Test
    void anOpenAiStyleRoleCountsAsTheModel() {
        Map<String, Object> state = Map.of("messages", List.of(Map.of("role", "assistant", "content", "ok")));

        assertThat(adapter.answer(request(List.of(text("x")), Map.of()), agent, state).get("parts"))
                .isEqualTo(List.of(Map.of("kind", "text", "text", "ok")));
    }

    @Test
    void answersTheAdapterCannotReadAreInvalid() {
        A2aRequest request = request(List.of(text("x")), Map.of());

        assertThatThrownBy(() -> adapter.answer(request, agent, Map.of())).isInstanceOf(A2aWireException.class);
        assertThatThrownBy(() -> adapter.answer(request, agent, Map.of("messages", "not a list")))
                .isInstanceOf(A2aWireException.class);
        assertThatThrownBy(() -> adapter.answer(request, agent,
                Map.of("messages", List.of(Map.of("type", "ai", "content", ""))))).isInstanceOf(A2aWireException.class)
                .hasMessageContaining("no content");
        assertThatThrownBy(() -> adapter.answer(request, agent,
                Map.of("messages", List.of(Map.of("type", "ai", "content", 42))))).isInstanceOf(A2aWireException.class);
    }

    @Test
    void aFailedRunNamesItsErrorTypeOnly() {
        assertThatThrownBy(() -> adapter.answer(request(List.of(text("x")), Map.of()), agent,
                Map.of("__error__", Map.of("error", "ValueError", "message", "secret detail"))))
                .isInstanceOf(A2aRuntimeAdapter.RunFailed.class)
                .hasMessage("the LangGraph run failed (ValueError)");
    }

    @Test
    void theCardIsMarkedAsTheGatewaysAndOffersNoStreaming() {
        Map<String, Object> card = adapter.card(agent);

        assertThat(card).containsEntry("name", "support").containsEntry("protocolVersion", "0.3.0")
                .containsEntry("url", "https://lg.example").containsEntry(A2aRuntimes.SYNTHESISED_KEY, true)
                .containsEntry(A2aRuntimes.RUNTIME_KEY, "LANGGRAPH");
        assertThat((String) card.get("description")).contains("support-agent");
        assertThat(card.get("skills")).asList().singleElement().asString().contains("id=run");
    }
}
