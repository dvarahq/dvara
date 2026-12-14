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
package com.dvarahq.a2a.core.routing;

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.routing.A2aServingRuntime;
import com.dvarahq.gateway.core.a2a.routing.A2aTaskRuntimeLookup;
import com.dvarahq.gateway.core.a2a.routing.A2aTaskRuntimeStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

/**
 * Sends an A2A hop to the agent runtime that should take it, for an agent whose config bundle entry lists
 * the runtimes serving it ({@link A2aAgent#routesByRuntime()}). An agent without them is not touched.
 *
 * <ul>
 *   <li>A <b>new</b> task (message/send or message/stream without a task id) goes to any runtime that is not draining,
 *       at random. The task id the answer names is remembered with that runtime.</li>
 *   <li>A <b>follow-up</b> (a message with a task id, tasks/get, tasks/cancel, tasks/resubscribe, the push config
 *       operations) goes to the runtime that holds the task: the one remembered, else the one the control plane names from the
 *       run record the runtime shipped. It is never sent to another runtime: one that no longer serves the agent is
 *       refused with {@value #RUNTIME_GONE_CODE}, naming it.</li>
 *   <li>A runtime that answers a follow-up that it does not hold the task ({@code 404}, or {@code TaskNotFoundError})
 *       makes the gateway ask the control plane once more, past what it remembered; the follow-up is sent again only when
 *       The control plane names another runtime that serves the agent ({@link #reroute}).</li>
 * </ul>
 *
 * The hop works on a copy of the agent pointed at the runtime: its endpoint is the address the runtime reported, and
 * its card is read from that address ({@code /.well-known/agent-card.json}), so the card's own address is checked
 * against the runtime it came from.
 */
public class A2aRuntimeRouter {

    private static final Logger log = LoggerFactory.getLogger(A2aRuntimeRouter.class);

    /** Every runtime serving the agent is draining (503). */
    public static final String NO_RUNTIME_CODE = "A2A_NO_RUNTIME";

    /** The runtime that holds the task no longer serves the agent (409). The follow-up is sent nowhere. */
    public static final String RUNTIME_GONE_CODE = "A2A_RUNTIME_GONE";

    /** The control plane holds no record of the task (404). */
    public static final String TASK_NOT_FOUND_CODE = "A2A_TASK_NOT_FOUND";

    /** Which runtime holds the task cannot be learned now (503). */
    public static final String TASK_RUNTIME_UNKNOWN_CODE = "A2A_TASK_RUNTIME_UNKNOWN";

    /** tasks/list of an agent served by several runtimes, which no one runtime can answer (400). */
    public static final String LIST_NOT_ROUTED_CODE = "A2A_TASKS_LIST_NOT_ROUTED";

    /** Where each runtime serves its Agent Card, under the address it reported. */
    public static final String CARD_PATH = "/.well-known/agent-card.json";

    /** The outcome of {@link #route}. */
    public sealed interface Outcome permits Routed, Refused {
    }

    /** The agent the hop is sent to: the copy pointed at a runtime, or the agent itself when it lists none. */
    public record Routed(A2aAgent agent) implements Outcome {
    }

    /** The hop is refused and sent nowhere. */
    public record Refused(int status, String code, String message) implements Outcome {
    }

    private final A2aTaskRuntimeStore store;
    private final A2aTaskRuntimeLookup lookup;
    private volatile Consumer<A2aAgent> onCopy = a -> { };

    public A2aRuntimeRouter(A2aTaskRuntimeStore store, A2aTaskRuntimeLookup lookup) {
        this.store = store != null ? store : A2aTaskRuntimeStore.inProcess(A2aTaskRuntimeStore.DEFAULT_LIFETIME);
        this.lookup = lookup != null ? lookup : A2aTaskRuntimeLookup.NONE;
    }

    /**
     * Called on each copy {@link #reroute} makes, so it gets what a resolved agent gets before it is sent (the peer
     * protocol chosen from its card).
     */
    public void setOnCopy(Consumer<A2aAgent> onCopy) {
        this.onCopy = onCopy != null ? onCopy : a -> { };
    }

    /** The runtime for this hop, as the class comment says. */
    public Outcome route(A2aAgent agent, A2aRequest request) {
        if (agent == null || !agent.routesByRuntime()) {
            return new Routed(agent);
        }
        String operation = request.getOperation();
        if ("tasks/list".equals(operation)) {
            return new Refused(400, LIST_NOT_ROUTED_CODE, "Agent '" + agent.getAgentId()
                    + "' is served by several runtimes, and tasks/list cannot be answered by one of them; read each "
                    + "task with tasks/get");
        }
        String taskId = taskId(request);
        if (taskId == null) {
            List<A2aServingRuntime> open = agent.getServingRuntimes().stream().filter(r -> !r.draining()).toList();
            if (open.isEmpty()) {
                return new Refused(503, NO_RUNTIME_CODE, "No runtime serving agent '" + agent.getAgentId()
                        + "' takes new tasks now: every one is draining");
            }
            return new Routed(copy(agent, open.get(ThreadLocalRandom.current().nextInt(open.size()))));
        }
        String held = store.find(request.getWorkspaceId(), agent.getAgentId(), taskId).orElse(null);
        if (held == null) {
            A2aTaskRuntimeLookup.Answer answer = ask(taskId);
            if (answer instanceof A2aTaskRuntimeLookup.Unknown) {
                return new Refused(404, TASK_NOT_FOUND_CODE, "Task '" + taskId + "' of agent '"
                        + agent.getAgentId() + "' is not known");
            }
            if (answer instanceof A2aTaskRuntimeLookup.Unavailable unavailable) {
                return new Refused(503, TASK_RUNTIME_UNKNOWN_CODE, "Which runtime holds task '" + taskId
                        + "' cannot be learned now: " + unavailable.why());
            }
            held = ((A2aTaskRuntimeLookup.Held) answer).runtimeId();
            store.remember(request.getWorkspaceId(), agent.getAgentId(), taskId, held);
        }
        Optional<A2aServingRuntime> runtime = serving(agent, held);
        if (runtime.isEmpty()) {
            log.warn("A2A follow-up refused: task {} of agent {} is held by runtime {}, which no longer serves it "
                    + "trace_id={}", taskId, agent.getAgentId(), held, request.getTraceId());
            return new Refused(409, RUNTIME_GONE_CODE, "Task '" + taskId + "' is held by runtime '" + held
                    + "', which no longer serves agent '" + agent.getAgentId() + "'");
        }
        return new Routed(copy(agent, runtime.get()));
    }

    /**
     * After the answer to a hop sent to a runtime: remembers the task the answer names with that runtime, so the
     * task's follow-ups go there. Nothing for an agent that was not routed or an answer that is an error.
     */
    public void remember(A2aRequest request, A2aResponse response) {
        A2aAgent agent = request.getResolvedAgent();
        if (agent == null || agent.getRoutedRuntimeId() == null || response == null
                || response.getHttpStatus() < 200 || response.getHttpStatus() >= 300) {
            return;
        }
        String taskId = answeredTaskId(response.getBody());
        if (taskId == null) {
            taskId = taskId(request);
        }
        if (taskId != null) {
            store.remember(request.getWorkspaceId(), agent.getAgentId(), taskId, agent.getRoutedRuntimeId());
        }
    }

    /** As {@link #remember(A2aRequest, A2aResponse)}, for a task a stream named. */
    public void rememberTask(A2aRequest request, String taskId) {
        A2aAgent agent = request.getResolvedAgent();
        if (agent != null && agent.getRoutedRuntimeId() != null && taskId != null && !taskId.isBlank()) {
            store.remember(request.getWorkspaceId(), agent.getAgentId(), taskId, agent.getRoutedRuntimeId());
        }
    }

    /**
     * A stream sent to a runtime, which remembers the first task id its events name with that runtime, so a follow-up
     * made while it still runs goes there too. The stream itself is not changed. The stream unchanged when the hop was
     * not routed.
     */
    public java.util.Iterator<com.dvarahq.gateway.core.a2a.A2aStreamEvent> remembering(A2aRequest request,
            java.util.Iterator<com.dvarahq.gateway.core.a2a.A2aStreamEvent> events) {
        A2aAgent agent = request.getResolvedAgent();
        if (agent == null || agent.getRoutedRuntimeId() == null || events == null) {
            return events;
        }
        return new java.util.Iterator<>() {
            private boolean learned;

            @Override
            public boolean hasNext() {
                return events.hasNext();
            }

            @Override
            @SuppressWarnings("unchecked")
            public com.dvarahq.gateway.core.a2a.A2aStreamEvent next() {
                com.dvarahq.gateway.core.a2a.A2aStreamEvent event = events.next();
                if (!learned && event != null && event.data() != null && !event.data().isBlank()) {
                    try {
                        Object tree = com.dvarahq.core.util.JsonMapper.instance().readValue(event.data(), Map.class);
                        String taskId = tree instanceof Map<?, ?> m ? answeredTaskId((Map<String, Object>) m) : null;
                        if (taskId != null) {
                            learned = true;
                            rememberTask(request, taskId);
                        }
                    } catch (Exception e) {
                        // not JSON: nothing to learn from this event
                    }
                }
                return event;
            }
        };
    }

    /**
     * When the runtime a follow-up went to answered that it does not hold the task: the control plane is asked once more, past
     * what this gateway remembered, and the copy for the runtime it names is returned when that is another runtime that
     * serves the agent. Empty otherwise: the answer stands and nothing is sent again.
     */
    public Optional<A2aAgent> reroute(A2aRequest request, A2aResponse answer) {
        A2aAgent agent = request.getResolvedAgent();
        if (agent == null || agent.getRoutedRuntimeId() == null || !notHeld(answer)) {
            return Optional.empty();
        }
        String taskId = taskId(request);
        if (taskId == null) {
            return Optional.empty();
        }
        if (!(ask(taskId) instanceof A2aTaskRuntimeLookup.Held held)
                || held.runtimeId().equals(agent.getRoutedRuntimeId())) {
            return Optional.empty();
        }
        Optional<A2aServingRuntime> runtime = serving(agent, held.runtimeId());
        if (runtime.isEmpty()) {
            return Optional.empty();
        }
        store.remember(request.getWorkspaceId(), agent.getAgentId(), taskId, held.runtimeId());
        log.info("A2A follow-up for task {} of agent {} sent again to runtime {} (runtime {} does not hold it) "
                + "trace_id={}", taskId, agent.getAgentId(), held.runtimeId(), agent.getRoutedRuntimeId(),
                request.getTraceId());
        A2aAgent next = copy(agent, runtime.get());
        onCopy.accept(next);
        return Optional.of(next);
    }

    /** A runtime's answer that it does not hold the task: {@code 404}, or the A2A {@code TaskNotFoundError}. */
    static boolean notHeld(A2aResponse answer) {
        if (answer == null) {
            return false;
        }
        if (answer.getHttpStatus() == 404) {
            return true;
        }
        Map<String, Object> error = answer.getUpstreamError();
        return error != null && error.get("code") instanceof Number code
                && code.intValue() == com.dvarahq.a2a.core.A2aRpcErrors.TASK_NOT_FOUND;
    }

    /** The task a hop follows up on, or null for one that starts a task. */
    @SuppressWarnings("unchecked")
    public static String taskId(A2aRequest request) {
        Map<String, Object> params = request.getParams();
        if (params == null) {
            return null;
        }
        String operation = request.getOperation();
        if (operation != null && operation.startsWith("message/")) {
            return params.get("message") instanceof Map<?, ?> m && ((Map<String, Object>) m).get("taskId")
                    instanceof String id && !id.isBlank() ? id : null;
        }
        if (params.get("id") instanceof String id && !id.isBlank()) {
            return id;
        }
        return params.get("taskId") instanceof String id && !id.isBlank() ? id : null;
    }

    /** The task id an answer names: a task's {@code id}, or a message's {@code taskId}, at either A2A version. */
    @SuppressWarnings("unchecked")
    static String answeredTaskId(Map<String, Object> body) {
        if (body == null) {
            return null;
        }
        Object result = body.containsKey("result") ? body.get("result") : body;
        if (!(result instanceof Map<?, ?> r)) {
            return null;
        }
        Map<String, Object> map = (Map<String, Object>) r;
        if (map.get("task") instanceof Map<?, ?> task && task.get("id") instanceof String id) {
            return id;
        }
        if (map.get("message") instanceof Map<?, ?> message && message.get("taskId") instanceof String id) {
            return id;
        }
        if (map.get("taskId") instanceof String id) {
            return id;
        }
        boolean task = "task".equals(map.get("kind")) || map.containsKey("status");
        return task && map.get("id") instanceof String id ? id : null;
    }

    private A2aTaskRuntimeLookup.Answer ask(String taskId) {
        try {
            A2aTaskRuntimeLookup.Answer answer = lookup.holderOf(taskId);
            return answer != null ? answer : new A2aTaskRuntimeLookup.Unavailable("no answer");
        } catch (RuntimeException e) {
            return new A2aTaskRuntimeLookup.Unavailable(e.getClass().getSimpleName());
        }
    }

    private static Optional<A2aServingRuntime> serving(A2aAgent agent, String runtimeId) {
        return agent.getServingRuntimes().stream().filter(r -> r.runtimeId().equals(runtimeId)).findFirst();
    }

    /** The agent pointed at {@code runtime}: its address, its card there, and nothing chosen for another address. */
    static A2aAgent copy(A2aAgent agent, A2aServingRuntime runtime) {
        String url = runtime.url().strip();
        String base = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        return agent.toBuilder()
                .endpointUrl(url)
                .cardUrl(base + CARD_PATH)
                .routedRuntimeId(runtime.runtimeId())
                .peerProtocol(null)
                .agentCard(null)
                .cardFetchedAt(null)
                .build();
    }
}
