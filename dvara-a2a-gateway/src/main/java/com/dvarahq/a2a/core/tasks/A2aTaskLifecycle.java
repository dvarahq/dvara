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
package com.dvarahq.a2a.core.tasks;

import com.dvarahq.a2a.core.A2aErrors;
import com.dvarahq.a2a.core.audit.A2aAuditEvents;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.id.Ids;
import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.core.util.TtlLruCache;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aSessionTracker;
import com.dvarahq.gateway.core.a2a.A2aTaskCreationCheck;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import com.dvarahq.gateway.core.a2a.A2aTaskState;
import com.fasterxml.jackson.core.type.TypeReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The A2A task lifecycle, as the gateway sees it. A task is no longer an opaque id: every task state
 * a peer reports, on {@code message:send}, {@code message:stream}, {@code tasks:get}, {@code tasks:list},
 * {@code tasks:cancel} and {@code tasks:resubscribe}, is observed against what this gateway saw before.
 *
 * <h2>Terminal states are final</h2>
 * Once a task is {@code COMPLETED}, {@code FAILED}, {@code CANCELED} or {@code REJECTED} it "cannot
 * restart" (A2A v1.0). The gateway holds the peer to that:
 * <ul>
 *   <li>A peer reporting the task in any <b>other</b> state afterwards, or streaming an artifact for it, is
 *       a post-terminal update. A unary answer carrying one is <b>refused</b> ({@code
 *       A2A_TASK_POST_TERMINAL_UPDATE}, 502); on a stream the event is <b>dropped</b>. Both are audited
 *       ({@code A2A_TASK_POST_TERMINAL_UPDATE}), because a peer doing this is broken or hostile.</li>
 *   <li>Re-reading a finished task in the same state is normal ({@code tasks:get} does it on every read) and
 *       passes, unless its artifacts changed: the same terminal state with different artifacts is a
 *       substituted result, and is refused the same way.</li>
 *   <li>A caller's {@code message:send} or {@code message:stream} into a task this gateway saw finish is
 *       refused before it reaches the peer ({@code A2A_TASK_TERMINAL}, 409): a refinement is a new task.</li>
 * </ul>
 *
 * <h2>{@code auth-required} is a state a peer can demand</h2>
 * A peer parking a task on {@code AUTH_REQUIRED} is telling the caller to go and authenticate. Each
 * workspace decides what the gateway does with that, with the governance setting {@value #AUTH_REQUIRED_KEY}:
 * <ul>
 *   <li>{@code allow} (the default, and the behaviour ): relayed, and audited
 *       ({@code A2A_TASK_AUTH_REQUIRED}).</li>
 *   <li>{@code deny}: the peer's credential prompt is not relayed; the caller gets
 *       {@code A2A_TASK_AUTH_REQUIRED_DENIED} (403) instead, and the refusal is audited.</li>
 *   <li>{@code approval}: relayed, but the caller's next message into that task, the one that carries the
 *       credential, waits at the human approval gate. Its pending approval names the matched rule
 *       {@code auth-required:<agent>}, so a reviewer sees it is a credential hand-over, not an ordinary
 *       approval rule.</li>
 * </ul>
 *
 * <h2>Scope</h2>
 * The record of what a task last reported is held in this process, per workspace, agent and task, for
 * {@link #DEFAULT_TTL_SECONDS} seconds. A task observed only on another pod, or only through a push
 * notification (which reaches the caller's webhook, not the gateway), is not known here, and is not
 * refused on that account.
 *
 * <h2>The same task created again and again is a loop</h2>
 * A refinement is a new task, so a caller stuck in a retry loop creates task after task, often each from a new
 * session. When a message that names no task is answered with a new task, the task is judged against the tasks the
 * same caller created before ({@link A2aTaskCreationCheck}). A loop is recorded as {@code A2A_LOOP_DETECTED} with
 * {@code scope=task_creation}. With the workspace's auto-kill on, the new task is cancelled at the peer, the session is
 * killed, and the caller gets {@code A2A_LOOP_DETECTED} (429) instead of the task. Without it the task is returned as
 * it is. Reads ({@code tasks:get}, {@code tasks:resubscribe}) and messages into a known task are never judged.
 */
public class A2aTaskLifecycle {

    private static final Logger log = LoggerFactory.getLogger(A2aTaskLifecycle.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    /** The per-workspace governance setting: {@code allow}, {@code deny} or {@code approval}. */
    public static final String AUTH_REQUIRED_KEY = "a2a.auth-required";
    /** The matched-rule prefix a credential hand-over carries at the approval gate. */
    public static final String AUTH_REQUIRED_RULE = "auth-required:";

    public static final String POST_TERMINAL_CODE = "A2A_TASK_POST_TERMINAL_UPDATE";
    public static final String TERMINAL_CODE = "A2A_TASK_TERMINAL";
    public static final String AUTH_REQUIRED_DENIED_CODE = "A2A_TASK_AUTH_REQUIRED_DENIED";

    static final int DEFAULT_TTL_SECONDS = 24 * 60 * 60;
    private static final int MAX_TRACKED_TASKS = 100_000;

    /** What a workspace does when a peer demands authentication. */
    public enum AuthRequiredPolicy {
        ALLOW, DENY, APPROVAL;

        static AuthRequiredPolicy parse(Object value) {
            if (value == null) {
                return ALLOW;
            }
            return switch (value.toString().trim().toLowerCase(Locale.ROOT)) {
                case "deny" -> DENY;
                case "approval", "require-approval", "require_approval" -> APPROVAL;
                default -> ALLOW;
            };
        }
    }

    /** One task state a peer reported: from a Task, a status update, or (state null) an artifact update. */
    record Observation(String taskId, A2aTaskState state, String artifactsFingerprint, boolean artifactUpdate) {
    }

    /** What the gateway last saw of a task. */
    record Tracked(A2aTaskState state, String artifactsFingerprint) {
    }

    /** The outcome of observing one report. */
    enum Verdict { ACCEPTED, POST_TERMINAL }

    private final TtlLruCache<Tracked> tasks;
    private final A2aAuditWriter auditWriter;
    private final WorkspaceRepository workspaceRepository;

    /** Judges each new task for a creation loop; null where there is none. */
    private volatile A2aTaskCreationCheck creationCheck;
    /** Kills the session of a creation loop when the workspace has auto-kill on. */
    private volatile A2aSessionTracker sessionTracker;
    /** The unary connector to the peer, to cancel a task created in a loop; null to leave it running. */
    private volatile java.util.function.Supplier<A2aFilter> peer;

    /**
     * Judge every new task for a creation loop.
     *
     * @param check   the check, or null for none
     * @param tracker the session tracker an auto-kill marks, or null
     * @param peer    the unary connector a cancel goes through, or null
     */
    public void setCreationCheck(A2aTaskCreationCheck check, A2aSessionTracker tracker,
                                 java.util.function.Supplier<A2aFilter> peer) {
        this.creationCheck = check;
        this.sessionTracker = tracker;
        this.peer = peer;
    }

    public A2aTaskLifecycle(A2aAuditWriter auditWriter, WorkspaceRepository workspaceRepository) {
        this(auditWriter, workspaceRepository, DEFAULT_TTL_SECONDS);
    }

    A2aTaskLifecycle(A2aAuditWriter auditWriter, WorkspaceRepository workspaceRepository, int ttlSeconds) {
        this.auditWriter = auditWriter;
        this.workspaceRepository = workspaceRepository;
        this.tasks = new TtlLruCache<>(MAX_TRACKED_TASKS, ttlSeconds);
    }

    // ------------------------------------------------------------------ caller side

    /**
     * Refuse a message into a task this gateway saw reach a terminal state; empty otherwise. Runs before the
     * hop reaches the peer, so a refused message is never counted as one.
     */
    public Optional<A2aResponse> refuseMessageToTerminalTask(A2aRequest request) {
        String taskId = messageTaskId(request);
        if (taskId == null) {
            return Optional.empty();
        }
        Tracked seen = tasks.get(key(request, taskId));
        if (seen == null || !seen.state().terminal()) {
            return Optional.empty();
        }
        Map<String, Object> p = payload(request, taskId);
        p.put("task_state", seen.state().wireName());
        emit(A2aAuditEvents.TASK_TERMINAL_REFUSED, request, p);
        return Optional.of(A2aErrors.error(409, TERMINAL_CODE,
                "Task " + taskId + " is " + seen.state().wireName() + ", a terminal state; it cannot accept further "
                        + "messages. Start a new task."));
    }

    /**
     * True when this message continues a task the peer parked on {@code AUTH_REQUIRED} and the workspace's
     * policy is {@code approval}: the message carries the credential, so a reviewer decides whether it goes.
     */
    public boolean continuationNeedsApproval(A2aRequest request) {
        String taskId = messageTaskId(request);
        if (taskId == null) {
            return false;
        }
        Tracked seen = tasks.get(key(request, taskId));
        return seen != null && seen.state() == A2aTaskState.AUTH_REQUIRED
                && policy(request.getWorkspaceId()) == AuthRequiredPolicy.APPROVAL;
    }

    // ------------------------------------------------------------------ peer side, unary

    /**
     * Observe every task state in a peer's successful answer. Returns the answer unchanged, or the refusal
     * that replaces it: a post-terminal update, or an {@code AUTH_REQUIRED} the workspace denies.
     */
    public A2aResponse inspect(A2aRequest request, A2aResponse response) {
        if (response == null || response.getBody() == null
                || response.getHttpStatus() < 200 || response.getHttpStatus() >= 300) {
            return response;
        }
        boolean creates = createsTask(request);
        for (Observation o : observations(response.getBody())) {
            boolean known = tasks.get(key(request, o.taskId())) != null;
            Optional<A2aResponse> refusal = apply(request, o);
            if (refusal.isEmpty() && creates && !known && o.state() != null) {
                creates = false;   // one task per message: judged once
                refusal = judgeCreation(request, o.taskId());
            }
            if (refusal.isPresent()) {
                return refusal.get();
            }
        }
        return response;
    }

    // ------------------------------------------------------------------ peer side, streamed

    /**
     * Wrap a peer's event stream. A post-terminal event is dropped (and audited); an {@code AUTH_REQUIRED}
     * the workspace denies replaces the event with an error event and ends the stream.
     */
    public Iterator<A2aStreamEvent> guard(A2aRequest request, Iterator<A2aStreamEvent> upstream) {
        return new Guarded(request, upstream);
    }

    private final class Guarded implements Iterator<A2aStreamEvent>,
            com.dvarahq.a2a.core.streaming.A2aUpstreamOutcome {
        private final A2aRequest request;
        private final Iterator<A2aStreamEvent> upstream;
        private A2aStreamEvent next;
        private boolean ended;
        /** True until the stream's new task has been judged for a creation loop. */
        private boolean creates;

        Guarded(A2aRequest request, Iterator<A2aStreamEvent> upstream) {
            this.request = request;
            this.upstream = upstream;
            this.creates = createsTask(request);
        }

        /** Why the peer's stream ended early, as it says. */
        @Override
        public String failureCode() {
            return com.dvarahq.a2a.core.streaming.A2aUpstreamOutcome.of(upstream);
        }

        @Override
        public boolean hasNext() {
            while (next == null && !ended && upstream.hasNext()) {
                A2aStreamEvent event = upstream.next();
                next = screen(event);
            }
            return next != null;
        }

        @Override
        public A2aStreamEvent next() {
            if (!hasNext()) {
                throw new NoSuchElementException();
            }
            A2aStreamEvent out = next;
            next = null;
            return out;
        }

        /** The event to deliver, or null to drop it. */
        private A2aStreamEvent screen(A2aStreamEvent event) {
            if (event == null || event.data() == null) {
                return event;
            }
            Map<String, Object> body;
            try {
                body = JsonMapper.instance().readValue(event.data(), MAP_TYPE);
            } catch (Exception e) {
                return event;   // not JSON: not a task report, and not ours to judge
            }
            for (Observation o : observations(body)) {
                boolean known = tasks.get(key(request, o.taskId())) != null;
                Optional<A2aResponse> refusal = apply(request, o);
                if (refusal.isEmpty() && creates && !known && o.state() != null) {
                    creates = false;   // the first event that names the new task: judged once
                    refusal = judgeCreation(request, o.taskId());
                }
                if (refusal.isEmpty()) {
                    continue;
                }
                if (POST_TERMINAL_CODE.equals(refusal.get().getErrorCode())) {
                    return null;   // ignored: the caller keeps the result it already has
                }
                ended = true;
                return A2aStreamEvent.of(errorJson(refusal.get()));
            }
            return event;
        }
    }

    // ------------------------------------------------------------------ task creation as a loop signal

    /** {@code A2A_LOOP_DETECTED}: the code a session's loop is refused with, and a creation loop under auto-kill. */
    public static final String LOOP_CODE = "A2A_LOOP_DETECTED";

    /** A message that asks for a new task: {@code message:send} or {@code message:stream} naming no task. */
    static boolean createsTask(A2aRequest request) {
        String op = request.getOperation();
        return op != null && (op.startsWith("message/") || op.startsWith("message:")) && messageTaskId(request) == null;
    }

    /** Who created the task: the API key (or the principal), and the source agent when one is known. */
    static String callerOf(A2aRequest request) {
        String caller = request.getApiKeyId() != null ? "key:" + request.getApiKeyId()
                : request.getPrincipal() != null ? "principal:" + request.getPrincipal() : null;
        if (caller != null && request.getSourceAgentId() != null) {
            caller += "|agent:" + request.getSourceAgentId();
        }
        return caller;
    }

    /**
     * A hash of the message's parts, in the internal form both versions are read into, so the same request sent at
     * v0.3 and at v1.0 is the same. The message id is left out: every message has a new one.
     */
    static String messageHash(A2aRequest request) {
        Object parts = request.getParams() != null && request.getParams().get("message") instanceof Map<?, ?> m
                ? m.get("parts") : null;
        String hash = fingerprint(parts);
        return hash != null ? hash : "unhashable";
    }

    /**
     * Judges a task the peer just created, once. A loop is recorded. With the workspace's auto-kill on, the task is
     * cancelled at the peer, the session is killed, and the refusal replaces the peer's answer. A check that fails is
     * logged and the task goes back: loop detection must not break a call.
     */
    private Optional<A2aResponse> judgeCreation(A2aRequest request, String taskId) {
        A2aTaskCreationCheck check = creationCheck;
        String caller = callerOf(request);
        if (check == null || caller == null) {
            return Optional.empty();
        }
        A2aTaskCreationCheck.Loop loop;
        try {
            loop = check.created(request.getWorkspaceId(), request.getApiKeyId(), caller, request.getTargetAgentId(),
                    request.getSkill(), messageHash(request));
        } catch (RuntimeException e) {
            log.warn("A2A task creation loop check failed for task {}: {}", taskId, e.getMessage());
            return Optional.empty();
        }
        if (loop == null) {
            return Optional.empty();
        }
        boolean cancelled = loop.autoKill() && cancelAtPeer(request, taskId);
        boolean killed = false;
        A2aSessionTracker tracker = sessionTracker;
        if (loop.autoKill() && request.getSessionId() != null && tracker != null) {
            tracker.killSession(request.getWorkspaceId(), request.getSessionId());
            killed = true;
        }
        Map<String, Object> p = payload(request, taskId);
        p.put("loop_type", loop.loopType());
        p.put("scope", A2aTaskCreationCheck.SCOPE);
        p.put("message", loop.message());
        p.put("source_agent_id", request.getSourceAgentId());
        p.put("skill", request.getSkill());
        p.put("auto_kill", loop.autoKill());
        p.put("task_cancelled", cancelled);
        p.put("session_killed", killed);
        emit(A2aAuditEvents.LOOP_DETECTED, request, p);
        log.warn("A2A task creation loop: workspace={} caller={} agent={} task={}: {}", request.getWorkspaceId(),
                caller, request.getTargetAgentId(), taskId, loop.message());
        if (!loop.autoKill()) {
            return Optional.empty();
        }
        return Optional.of(A2aErrors.error(429, LOOP_CODE, loop.message() + ". Task " + taskId
                + (cancelled ? " was cancelled." : " was not cancelled at the agent; cancel it with tasks/cancel.")));
    }

    /**
     * Cancels a task at the peer, through the unary connector, with the hop's own agent and credential. An
     * enforcement action: not a hop of the caller's, so it is not recorded as one. False when it did not succeed.
     */
    private boolean cancelAtPeer(A2aRequest request, String taskId) {
        java.util.function.Supplier<A2aFilter> source = peer;
        A2aFilter connector = source == null ? null : source.get();
        if (connector == null || request.getResolvedAgent() == null) {
            return false;
        }
        A2aRequest cancel = A2aRequest.builder()
                .workspaceId(request.getWorkspaceId())
                .principal(request.getPrincipal())
                .apiKeyId(request.getApiKeyId())
                .sourceAgentId(request.getSourceAgentId())
                .targetAgentId(request.getTargetAgentId())
                .operation("tasks/cancel")
                .params(new java.util.LinkedHashMap<>(Map.of("id", taskId)))
                .traceId(request.getTraceId())
                .sessionId(request.getSessionId())
                .protocolVersion(request.getProtocolVersion())
                .delegatedToken(request.getDelegatedToken())
                .agentCallHeader(request.getAgentCallHeader()).agentCall(request.getAgentCall())
                .resolvedCredential(request.getResolvedCredential())
                .resolvedAgent(request.getResolvedAgent())
                .build();
        try {
            A2aResponse answer = connector.filter(cancel, r -> A2aErrors.error(500, "a2a_internal_error",
                    "No peer to send the cancel to"));
            return answer != null && answer.getHttpStatus() >= 200 && answer.getHttpStatus() < 300
                    && answer.getErrorCode() == null;
        } catch (RuntimeException e) {
            log.warn("Could not cancel A2A task {} at agent {}: {}", taskId, request.getTargetAgentId(),
                    e.getMessage());
            return false;
        }
    }

    // ------------------------------------------------------------------ the rules

    /** Record one report and decide it. */
    private Optional<A2aResponse> apply(A2aRequest request, Observation o) {
        Tracked before = tasks.get(key(request, o.taskId()));
        if (verdict(before, o) == Verdict.POST_TERMINAL) {
            Map<String, Object> p = payload(request, o.taskId());
            p.put("previous_state", before.state().wireName());
            p.put("reported_state", o.artifactUpdate() ? "ARTIFACT_UPDATE"
                    : o.state() == null ? null : o.state().wireName());
            p.put("reason", o.artifactUpdate() ? "artifact after a terminal state"
                    : before.state() == o.state() ? "artifacts changed after a terminal state"
                    : "state changed after a terminal state");
            emit(A2aAuditEvents.TASK_POST_TERMINAL_UPDATE, request, p);
            log.warn("A2A peer {} reported task {} after it was {}: {}", request.getTargetAgentId(), o.taskId(),
                    before.state().wireName(), p.get("reason"));
            return Optional.of(A2aErrors.error(502, POST_TERMINAL_CODE,
                    "The upstream agent reported task " + o.taskId() + " again after it was "
                            + before.state().wireName() + "; a terminal task cannot change"));
        }
        record(request, before, o);
        if (o.state() == A2aTaskState.AUTH_REQUIRED) {
            AuthRequiredPolicy policy = policy(request.getWorkspaceId());
            Map<String, Object> p = payload(request, o.taskId());
            p.put("policy", policy.name().toLowerCase(Locale.ROOT));
            p.put("relayed", policy != AuthRequiredPolicy.DENY);
            emit(A2aAuditEvents.TASK_AUTH_REQUIRED, request, p);
            if (policy == AuthRequiredPolicy.DENY) {
                return Optional.of(A2aErrors.error(403, AUTH_REQUIRED_DENIED_CODE,
                        "The upstream agent asked for authentication on task " + o.taskId()
                                + ", and this workspace does not relay a peer's authentication request"));
            }
        }
        return Optional.empty();
    }

    /** The transition rule, pure: {@code before} is what the gateway last saw, null when nothing. */
    static Verdict verdict(Tracked before, Observation o) {
        if (before == null || !before.state().terminal()) {
            return Verdict.ACCEPTED;
        }
        if (o.artifactUpdate()) {
            return Verdict.POST_TERMINAL;
        }
        if (o.state() == null || o.state() == A2aTaskState.UNKNOWN) {
            return Verdict.ACCEPTED;   // says nothing we can hold it to
        }
        if (!before.state().mayBeFollowedBy(o.state())) {
            return Verdict.POST_TERMINAL;
        }
        boolean bothKnown = before.artifactsFingerprint() != null && o.artifactsFingerprint() != null;
        return bothKnown && !before.artifactsFingerprint().equals(o.artifactsFingerprint())
                ? Verdict.POST_TERMINAL : Verdict.ACCEPTED;
    }

    /** Test seam: the rule over a state the gateway saw and one reported next. */
    static Verdict verdict(A2aTaskState seen, A2aTaskState reported) {
        return verdict(seen == null ? null : new Tracked(seen, null), new Observation("t", reported, null, false));
    }

    private void record(A2aRequest request, Tracked before, Observation o) {
        if (o.artifactUpdate() || o.state() == null || o.state() == A2aTaskState.UNKNOWN) {
            return;
        }
        String fingerprint = o.artifactsFingerprint();
        if (fingerprint == null && before != null && before.state() == o.state()) {
            fingerprint = before.artifactsFingerprint();
        }
        tasks.put(key(request, o.taskId()), new Tracked(o.state(), fingerprint));
    }

    AuthRequiredPolicy policy(String workspaceId) {
        if (workspaceRepository == null || workspaceId == null) {
            return AuthRequiredPolicy.ALLOW;
        }
        try {
            return workspaceRepository.findById(workspaceId)
                    .map(w -> w.governanceSettings() == null ? null : w.governanceSettings().get(AUTH_REQUIRED_KEY))
                    .map(AuthRequiredPolicy::parse)
                    .orElse(AuthRequiredPolicy.ALLOW);
        } catch (RuntimeException e) {
            // A policy the gateway cannot read is not a reason to relay a credential prompt unexamined, nor to
            // break every task: the default is what the workspace had before it could choose.
            log.warn("Could not read {} for workspace {}: {}", AUTH_REQUIRED_KEY, workspaceId, e.getMessage());
            return AuthRequiredPolicy.ALLOW;
        }
    }

    // ------------------------------------------------------------------ reading the wire

    /**
     * Every task report in a peer's answer or stream event, in either spelling: v1.0 wraps it
     * ({@code task}, {@code statusUpdate}, {@code artifactUpdate}); v0.3 discriminates on {@code kind}
     * ({@code task}, {@code status-update}, {@code artifact-update}); {@code tasks:list} answers
     * {@code {tasks: [...]}}; a JSON-RPC envelope is unwrapped first.
     */
    @SuppressWarnings("unchecked")
    static List<Observation> observations(Map<String, Object> body) {
        List<Observation> out = new ArrayList<>();
        if (body == null) {
            return out;
        }
        if ("2.0".equals(body.get("jsonrpc")) && body.get("result") instanceof Map<?, ?> result) {
            body = (Map<String, Object>) result;
        }
        if (body.get("task") instanceof Map<?, ?> task) {
            addTask(out, (Map<String, Object>) task);
        }
        if (body.get("statusUpdate") instanceof Map<?, ?> su) {
            addStatus(out, (Map<String, Object>) su);
        }
        if (body.get("artifactUpdate") instanceof Map<?, ?> au) {
            addArtifact(out, (Map<String, Object>) au);
        }
        if (body.get("tasks") instanceof List<?> list) {
            for (Object t : list) {
                if (t instanceof Map<?, ?> m) {
                    addTask(out, (Map<String, Object>) m);
                }
            }
        }
        Object kind = body.get("kind");
        if ("status-update".equals(kind)) {
            addStatus(out, body);
        } else if ("artifact-update".equals(kind)) {
            addArtifact(out, body);
        } else if ("task".equals(kind) || (kind == null && body.get("id") instanceof String
                && body.get("status") instanceof Map<?, ?>)) {
            addTask(out, body);
        }
        return out;
    }

    private static void addTask(List<Observation> out, Map<String, Object> task) {
        if (task.get("id") instanceof String id && !id.isBlank()) {
            out.add(new Observation(id, state(task.get("status")),
                    task.containsKey("artifacts") ? fingerprint(task.get("artifacts")) : null, false));
        }
    }

    private static void addStatus(List<Observation> out, Map<String, Object> update) {
        if (update.get("taskId") instanceof String id && !id.isBlank()) {
            out.add(new Observation(id, state(update.get("status")), null, false));
        }
    }

    private static void addArtifact(List<Observation> out, Map<String, Object> update) {
        if (update.get("taskId") instanceof String id && !id.isBlank()) {
            out.add(new Observation(id, null, null, true));
        }
    }

    private static A2aTaskState state(Object status) {
        return status instanceof Map<?, ?> s && s.get("state") != null ? A2aTaskState.parse(s.get("state").toString()) : null;
    }

    /** SHA-256 of the artifacts in a canonical form, so a peer re-serialising them in another key order is the same. */
    static String fingerprint(Object artifacts) {
        try {
            byte[] canonical = JsonMapper.instance().writeValueAsBytes(canonical(artifacts));
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical);
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            return null;   // not comparable is not a violation
        }
    }

    private static Object canonical(Object value) {
        if (value instanceof Map<?, ?> m) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            m.forEach((k, v) -> sorted.put(String.valueOf(k), canonical(v)));
            return sorted;
        }
        if (value instanceof List<?> l) {
            List<Object> out = new ArrayList<>(l.size());
            l.forEach(v -> out.add(canonical(v)));
            return out;
        }
        return value;
    }

    /** The task a caller's message continues: {@code params.message.taskId}. */
    static String messageTaskId(A2aRequest request) {
        String op = request.getOperation();
        if (op != null && !op.startsWith("message/") && !op.startsWith("message:")) {
            return null;
        }
        if (request.getParams() != null && request.getParams().get("message") instanceof Map<?, ?> m
                && m.get("taskId") instanceof String id && !id.isBlank()) {
            return id;
        }
        return null;
    }

    private static String key(A2aRequest request, String taskId) {
        return request.getWorkspaceId() + "/" + request.getTargetAgentId() + "/" + taskId;
    }

    private static Map<String, Object> payload(A2aRequest request, String taskId) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("target_agent_id", request.getTargetAgentId());
        p.put("operation", request.getOperation());
        p.put("task_id", taskId);
        p.put("principal", request.getPrincipal());
        p.put("api_key_id", request.getApiKeyId());
        p.put("session_id", request.getSessionId());
        p.put("trace_id", request.getTraceId());
        return p;
    }

    private void emit(String eventType, A2aRequest request, Map<String, Object> payload) {
        if (auditWriter == null) {
            return;
        }
        try {
            auditWriter.write(new AuditEvent(Ids.newId(), java.time.Instant.now(),
                    request.getWorkspaceId(), eventType, payload));
        } catch (Exception e) {
            log.warn("Failed to write A2A audit event {}: {}", eventType, e.getMessage());
        }
    }

    private static String errorJson(A2aResponse refusal) {
        try {
            return JsonMapper.instance().writeValueAsString(refusal.getBody());
        } catch (Exception e) {
            return "{\"error\":{\"code\":\"" + refusal.getErrorCode().toLowerCase(Locale.ROOT)
                    + "\",\"type\":\"a2a_error\"}}";
        }
    }
}
