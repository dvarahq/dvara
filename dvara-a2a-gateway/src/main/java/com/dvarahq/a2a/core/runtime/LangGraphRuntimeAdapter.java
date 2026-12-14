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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Fronts an agent on LangGraph Platform (LangSmith Deployments or a self-hosted LangGraph server) through its
 * HTTP runs API.
 *
 * <p><b>Send.</b> A {@code message/send} hop becomes a stateless run that waits for its result:
 * {@code POST <endpoint>/runs/wait} with {@code assistant_id} (the agent's runtime target) and
 * {@code input.messages} holding one user message, the hop's text parts joined by blank lines. The A2A message and
 * context ids go in the run's {@code metadata}. The key is the agent's credential, sent as {@code X-API-Key} for an
 * {@code API_KEY} agent, which is the header LangGraph Platform reads.</p>
 *
 * <p><b>Refused before the hop counts</b> ({@code A2A_UNTRANSLATABLE}): file and data parts, a message that names a
 * task (a run here answers with a message, never a task, so there is no task to continue), and a push notification
 * config. A message with no text is invalid params.</p>
 *
 * <p><b>Answer.</b> The run's final state. Its last AI message becomes the A2A answer: text content as one text part,
 * any other content block as a data part, so nothing is dropped. A state with no {@code messages} comes back whole as
 * one data part. A state that has messages but no AI message, or an empty answer, is a failed hop
 * ({@code A2A_UPSTREAM_INVALID_RESPONSE}). A run LangGraph reports as failed ({@code __error__}) is
 * {@code A2A_UPSTREAM_ERROR}.</p>
 *
 * <p>Threads (multi-turn by {@code contextId}) and streaming ({@code /runs/stream}) are the next steps; see
 * {@code docs/plans/3001-front-agent-runtimes.md}.</p>
 */
public final class LangGraphRuntimeAdapter implements A2aRuntimeAdapter {

    /** The stateless run that waits for its output. */
    static final String RUNS_WAIT = "/runs/wait";

    @Override
    public A2aRuntimeType type() {
        return A2aRuntimeType.LANGGRAPH;
    }

    @Override
    @SuppressWarnings("unchecked")
    public A2aRestBinding.Call send(A2aRequest request, A2aAgent agent) {
        Map<String, Object> params = request.getParams();
        if (params == null || !(params.get("message") instanceof Map<?, ?> m)) {
            throw A2aWireException.invalid("params.message", "a message with role and parts is required");
        }
        Map<String, Object> message = (Map<String, Object>) m;
        if (params.get("configuration") instanceof Map<?, ?> configuration
                && configuration.get("pushNotificationConfig") != null) {
            throw A2aWireException.untranslatable("params.configuration.pushNotificationConfig",
                    "a LangGraph agent fronted by the gateway sends no push notifications");
        }
        if (message.get("taskId") instanceof String taskId && !taskId.isBlank()) {
            throw A2aWireException.untranslatable("params.message.taskId",
                    "a LangGraph agent fronted by the gateway answers with messages, not tasks");
        }
        StringBuilder text = new StringBuilder();
        if (message.get("parts") instanceof List<?> parts) {
            for (Object p : parts) {
                if (!(p instanceof Map<?, ?> part)) {
                    throw A2aWireException.invalid("params.message.parts", "each part must be an object");
                }
                Object kind = part.get("kind");
                if (!"text".equals(kind)) {
                    throw A2aWireException.untranslatable("params.message.parts",
                            "a LangGraph agent fronted by the gateway takes text parts only, not " + kind);
                }
                if (part.get("text") instanceof String s && !s.isEmpty()) {
                    if (!text.isEmpty()) {
                        text.append("\n\n");
                    }
                    text.append(s);
                }
            }
        }
        if (text.isEmpty()) {
            throw A2aWireException.invalid("params.message.parts", "the message has no text");
        }

        Map<String, Object> human = new LinkedHashMap<>();
        human.put("role", "user");
        human.put("content", text.toString());
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("messages", List.of(human));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("assistant_id", agent.getRuntime().getTarget());
        body.put("input", input);
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (message.get("messageId") instanceof String id && !id.isBlank()) {
            metadata.put("a2a_message_id", id);
        }
        if (message.get("contextId") instanceof String contextId && !contextId.isBlank()) {
            metadata.put("a2a_context_id", contextId);
        }
        if (!metadata.isEmpty()) {
            body.put("metadata", metadata);
        }
        return new A2aRestBinding.Call("POST", RUNS_WAIT, Map.of(), body);
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Object> answer(A2aRequest request, A2aAgent agent, Map<String, Object> body) {
        if (body == null || body.isEmpty()) {
            throw A2aWireException.invalid("result", "the LangGraph run answered nothing");
        }
        if (body.get("__error__") instanceof Map<?, ?> error) {
            Object type = error.get("error");
            throw new RunFailed("the LangGraph run failed" + (type instanceof String t && !t.isBlank()
                    ? " (" + t + ")" : ""));
        }
        List<Map<String, Object>> parts = new ArrayList<>();
        if (body.get("messages") instanceof List<?> messages) {
            Map<String, Object> last = lastAiMessage(messages);
            if (last == null) {
                throw A2aWireException.invalid("result.messages", "the run's state has no AI message");
            }
            addContent(parts, last.get("content"));
        } else if (body.containsKey("messages")) {
            throw A2aWireException.invalid("result.messages", "messages must be a list");
        } else {
            parts.add(dataPart(body));
        }
        if (parts.isEmpty()) {
            throw A2aWireException.invalid("result.messages", "the AI message has no content");
        }

        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("kind", "message");
        answer.put("messageId", "dvara-" + UUID.randomUUID());
        answer.put("role", "agent");
        answer.put("parts", parts);
        if (request.getParams() != null && request.getParams().get("message") instanceof Map<?, ?> sent
                && sent.get("contextId") instanceof String contextId && !contextId.isBlank()) {
            answer.put("contextId", contextId);
        }
        return answer;
    }

    @Override
    public Map<String, Object> card(A2aAgent agent) {
        A2aAgentRuntime runtime = agent.getRuntime();
        String description = runtime.getDescription() != null && !runtime.getDescription().isBlank()
                ? runtime.getDescription()
                : "LangGraph assistant '" + runtime.getTarget() + "', fronted by the DVARA gateway";
        Map<String, Object> skill = new LinkedHashMap<>();
        skill.put("id", "run");
        skill.put("name", "Run " + runtime.getTarget());
        skill.put("description", description);
        skill.put("tags", List.of("langgraph"));

        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("streaming", false);
        capabilities.put("pushNotifications", false);

        Map<String, Object> card = new LinkedHashMap<>();
        card.put("name", agent.getAgentId());
        card.put("description", description);
        card.put("url", agent.getEndpointUrl());
        card.put("version", "1.0.0");
        card.put("protocolVersion", "0.3.0");
        card.put("capabilities", capabilities);
        card.put("defaultInputModes", List.of("text/plain"));
        card.put("defaultOutputModes", List.of("text/plain", "application/json"));
        card.put("skills", List.of(skill));
        card.put(A2aRuntimes.SYNTHESISED_KEY, true);
        card.put(A2aRuntimes.RUNTIME_KEY, A2aRuntimeType.LANGGRAPH.name());
        return card;
    }

    /** The last message of the state written by the model: LangChain's {@code type: ai}, or an OpenAI-style role. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> lastAiMessage(List<?> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof Map<?, ?> m) {
                Object type = m.get("type");
                Object role = m.get("role");
                if ("ai".equals(type) || "AIMessage".equals(type) || "AIMessageChunk".equals(type)
                        || "assistant".equals(role) || "ai".equals(role)) {
                    return (Map<String, Object>) m;
                }
            }
        }
        return null;
    }

    /** Text content as text parts, joined when adjacent; any other content block as a data part. */
    @SuppressWarnings("unchecked")
    private static void addContent(List<Map<String, Object>> parts, Object content) {
        if (content instanceof String s) {
            if (!s.isEmpty()) {
                parts.add(textPart(s));
            }
            return;
        }
        if (!(content instanceof List<?> blocks)) {
            if (content != null) {
                throw A2aWireException.invalid("result.messages.content", "content must be text or a list of blocks");
            }
            return;
        }
        StringBuilder text = new StringBuilder();
        for (Object block : blocks) {
            if (block instanceof String s) {
                text.append(s);
            } else if (block instanceof Map<?, ?> b && "text".equals(b.get("type")) && b.get("text") instanceof String s) {
                text.append(s);
            } else if (block instanceof Map<?, ?> b) {
                if (!text.isEmpty()) {
                    parts.add(textPart(text.toString()));
                    text.setLength(0);
                }
                parts.add(dataPart((Map<String, Object>) b));
            } else {
                throw A2aWireException.invalid("result.messages.content", "a content block must be text or an object");
            }
        }
        if (!text.isEmpty()) {
            parts.add(textPart(text.toString()));
        }
    }

    private static Map<String, Object> textPart(String text) {
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("kind", "text");
        part.put("text", text);
        return part;
    }

    private static Map<String, Object> dataPart(Map<String, Object> data) {
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("kind", "data");
        part.put("data", new LinkedHashMap<>(data));
        return part;
    }
}
