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
package com.dvarahq.mcp.core.filter;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.mcp.McpApprovals;
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpSessionKills;
import com.dvarahq.gateway.core.mcp.task.InMemoryMcpTaskRegistry;
import com.dvarahq.gateway.core.mcp.task.McpTaskApproval;
import com.dvarahq.gateway.core.mcp.task.McpTaskRecord;
import com.dvarahq.gateway.core.mcp.task.McpTaskRegistry;
import com.dvarahq.mcp.core.tasks.McpTaskHandles;
import com.dvarahq.mcp.core.tasks.McpTasks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The MCP Tasks extension's rules on the governed chain.
 *
 * <ul>
 *   <li><b>Creating a task.</b> A {@code tools/call} the server answered with a task ({@code resultType: "task"}) gets
 *       the gateway's sealed handle in place of the server's {@code taskId} ({@link McpTaskHandles}), naming the
 *       workspace, the server and the caller. Recorded as {@value #CREATED_EVENT}.</li>
 *   <li><b>Using a task.</b> {@code tasks/get}, {@code tasks/update} and {@code tasks/cancel} go on only for the
 *       caller that created the task: "only the creating key may read or update a task".
 *       Any other caller is told the task was not found, as for a task that does not exist, so a task's existence is
 *       not disclosed. An update is recorded as {@value #UPDATED_EVENT} with the keys it answered, never the answers;
 *       a cancel as {@value #CANCEL_REQUESTED_EVENT}.</li>
 *   <li><b>A task the call did not negotiate.</b> The connector refuses it (the extension: "A server MUST NOT return
 *       CreateTaskResult to a client that did not include the extension capability on its request"); this filter
 *       records it as {@value #REFUSED_EVENT} with reason {@value #SERVER_NOT_NEGOTIATED}.</li>
 * </ul>
 *
 * <p><b>Governance across the task's life.</b> Each task has a record in the {@link McpTaskRegistry}, shared
 * by the gateways of a cluster.</p>
 * <ul>
 *   <li><b>Every status change is recorded</b>, once, as {@value #STATUS_CHANGED_EVENT}: the status a {@code tasks/get}
 *       answer shows is compared with the last one the registry holds.</li>
 *   <li><b>A per-task call budget.</b> Each task method on a task counts one call; a task that has made
 *       {@code dvara.mcp-gateway.tasks.max-calls} is cancelled by the gateway.</li>
 *   <li><b>Cancelling as an enforcement action.</b> A task is cancelled by the gateway when the session it was
 *       created in is killed, when it is cancelled in the control plane (a SESSION entry {@code mcp-task:<workspace>/<ref>}
 *       on the revocation list), or when it uses its budget. The server is sent {@code tasks/cancel} once; from then
 *       on {@code tasks/get} answers {@code status: "cancelled"} without reaching the server, {@code tasks/update} is
 *       refused and {@code tasks/cancel} is acknowledged. Recorded as {@value #CANCELLED_EVENT}.</li>
 * </ul>
 *
 * <p><b>The approval a task runs under.</b> A {@code tools/call} the approval gate held and then allowed names
 * the approval on the request. When the server answers with a task, the approval is bound to it: sealed into the
 * task's id, kept in its registry record and written to the approval's row ({@value #APPROVAL_BOUND_EVENT}). Each
 * {@code tasks/get} and {@code tasks/update} is then checked against that binding, not held again
 * ({@value #APPROVAL_USED_EVENT}). A task whose approval has ended is cancelled by the gateway
 * ({@value #APPROVAL_EXPIRED_EVENT}); a cancelled task's approval is revoked ({@value #APPROVAL_REVOKED_EVENT}).</p>
 *
 * <p>Order 110: just after authentication (100), which names the caller, and before anything counts the call.</p>
 */
public class McpTaskFilter implements McpFilter {

    private static final Logger log = LoggerFactory.getLogger(McpTaskFilter.class);

    public static final String CREATED_EVENT = "MCP_TASK_CREATED";
    public static final String UPDATED_EVENT = "MCP_TASK_UPDATED";
    public static final String CANCEL_REQUESTED_EVENT = "MCP_TASK_CANCEL_REQUESTED";
    public static final String REFUSED_EVENT = "MCP_TASK_REFUSED";
    /** A task's status changed, as the gateway saw it. */
    public static final String STATUS_CHANGED_EVENT = "MCP_TASK_STATUS_CHANGED";
    /** The gateway cancelled a task. */
    public static final String CANCELLED_EVENT = "MCP_TASK_CANCELLED";

    /** The error code of an update of a task the gateway cancelled. */
    public static final String TASK_CANCELLED = "MCP_TASK_CANCELLED";

    /** The session the task was created in was killed. */
    public static final String REASON_SESSION_KILLED = "session_killed";
    /** An administrator cancelled the task in the control plane. */
    public static final String REASON_ADMIN = "admin";
    /** The task made the most calls one task may make. */
    public static final String REASON_BUDGET = "budget";

    /** The calls one task may make when nothing else is set. */
    public static final long DEFAULT_MAX_CALLS = 1_000;

    /** An approval was bound to the task its call created. */
    public static final String APPROVAL_BOUND_EVENT = "MCP_APPROVAL_TASK_BOUND";
    /** A {@code tasks/get} or {@code tasks/update} was checked against the task's approval and went on. */
    public static final String APPROVAL_USED_EVENT = "MCP_APPROVAL_TASK_USED";
    /** The task's approval ended while the task ran; the gateway cancelled the task. */
    public static final String APPROVAL_EXPIRED_EVENT = "MCP_APPROVAL_TASK_EXPIRED";
    /** The task was cancelled, so its approval no longer covers it. */
    public static final String APPROVAL_REVOKED_EVENT = "MCP_APPROVAL_TASK_REVOKED";
    /** Why the gateway cancelled a task: its approval ended. */
    public static final String REASON_APPROVAL_EXPIRED = "approval_expired";
    /** Why the gateway cancelled a task: its approval was revoked in the control plane. */
    public static final String REASON_APPROVAL_REVOKED = "approval_revoked";
    /** Why an approval was revoked: the task's owner cancelled it. */
    public static final String REASON_OWNER_CANCELLED = "owner_cancelled";
    /** Refusal codes for a task call the task's approval does not cover. */
    public static final String APPROVAL_NOT_BOUND = "MCP_APPROVAL_NOT_BOUND";
    public static final String APPROVAL_UNAVAILABLE = "MCP_APPROVAL_UNAVAILABLE";
    public static final String APPROVAL_REVOKED = "MCP_APPROVAL_REVOKED";
    /** The reason a task call is refused when its tool needs approval and no approval step is installed. */
    public static final String REASON_APPROVAL_NOT_INSTALLED = "approval_not_installed";
    /** A loop was found in a task's answers or in its caller's task creations (the session plane's event). */
    public static final String LOOP_EVENT = "AGENT_LOOP_DETECTED";
    /** Why the gateway cancelled a task: a loop was found and the workspace has auto-kill on. */
    public static final String REASON_LOOP = "loop_detected";
    /** The error code of a task call refused as part of a loop, as a session's call is. */
    public static final String LOOP_DETECTED = "AGENT_LOOP_DETECTED";

    /** The longest an approval covers a task when nothing else is set. */
    public static final Duration DEFAULT_APPROVAL_MAX_AGE = Duration.ofDays(1);

    /** The error code of a task the caller may not use, or that does not exist. */
    public static final String NOT_FOUND = "MCP_TASK_NOT_FOUND";
    /** The error code of a task the gateway could not carry. */
    public static final String NOT_CARRIED = "MCP_TASK_NOT_CARRIED";

    /** The caller is not the one that created the task. */
    public static final String OTHER_OWNER = "other_owner";
    /** The server answered with a task the call did not negotiate. */
    public static final String SERVER_NOT_NEGOTIATED = "server_not_negotiated";
    /** The server answered with a task the gateway could not give a handle for. */
    public static final String NOT_SEALABLE = "not_sealable";

    /** At most this many input-response keys are recorded on one update. */
    static final int MAX_KEYS = 32;

    private final McpTaskHandles handles;
    private final AuditWriter auditWriter;
    private final Clock clock;
    private final McpTaskRegistry registry;
    /** Which sessions are killed and which tasks an operator cancelled; this gateway's kills only by default. */
    private final McpSessionKills sessionKills;
    private final long maxCalls;
    /**
     * The approval step; null where there is none. It comes from an approvals add-on; without it the
     * plane holds no call, so no task runs under an approval and none is checked.
     */
    private McpApprovals approvals;
    private Duration approvalMaxAge = DEFAULT_APPROVAL_MAX_AGE;
    /**
     * With no approval step, the rules that would hold a call; a task call whose tool they hold is refused, as
     * a call is. Null where none is set.
     */
    private McpApprovalHolds holdsWithoutApprovals;
    /**
     * Finds a task's server, with its synced catalog, by server id and workspace id, so its approval check
     * reads the tool's hints as a call does. This filter runs before the registry resolves the server. Null where
     * there is none, and then the gate is asked without the server.
     */
    private java.util.function.BiFunction<String, String, java.util.Optional<com.dvarahq.gateway.core.mcp.McpServer>>
            servers;
    /** Loop detection across a task's life; null where there is none. */
    private com.dvarahq.gateway.core.mcp.task.McpTaskLoopCheck loops;
    /** The sessions an auto-kill also marks, for the control plane's sessions page; null where there is none. */
    private com.dvarahq.gateway.core.mcp.McpSessionTracker sessionTracker;
    private io.micrometer.core.instrument.MeterRegistry meters;

    public McpTaskFilter(McpTaskHandles handles, AuditWriter auditWriter, Clock clock) {
        this(handles, auditWriter, clock, null, null, DEFAULT_MAX_CALLS);
    }

    /**
     * @param registry     where task records are kept; a registry in this process when null
     * @param sessionKills which sessions are killed and which tasks are cancelled;
     *                     {@link McpSessionKills#thisGatewayOnly()} when null
     * @param maxCalls     the calls one task may make; at least 1
     */
    public McpTaskFilter(McpTaskHandles handles, AuditWriter auditWriter, Clock clock, McpTaskRegistry registry,
                         McpSessionKills sessionKills, long maxCalls) {
        this.handles = handles != null ? handles : McpTaskHandles.UNAVAILABLE;
        this.auditWriter = auditWriter;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.registry = registry != null ? registry : new InMemoryMcpTaskRegistry();
        this.sessionKills = sessionKills != null ? sessionKills : McpSessionKills.thisGatewayOnly();
        this.maxCalls = Math.max(1, maxCalls);
    }

    /**
     * Binds approvals to the tasks their calls create, and checks each task call against its task's approval.
     *
     * @param approvals the approval step, or null for none
     * @param maxAge    the longest an approval covers a task; {@link #DEFAULT_APPROVAL_MAX_AGE} when null or not
     *                  positive
     */
    public void setApprovals(McpApprovals approvals, Duration maxAge) {
        this.approvals = approvals;
        this.approvalMaxAge = maxAge != null && !maxAge.isNegative() && !maxAge.isZero() ? maxAge
                : DEFAULT_APPROVAL_MAX_AGE;
    }

    /**
     * How a task's approval check finds the task's server: by server id, then workspace id. The registry's
     * server cache, the same one a call is resolved through.
     */
    public void setServers(java.util.function.BiFunction<String, String,
            java.util.Optional<com.dvarahq.gateway.core.mcp.McpServer>> servers) {
        this.servers = servers;
    }

    /**
     * Judges a task's answers and its caller's task creations for loops, with the workspace's loop settings.
     *
     * @param loops   the loop check, or null for none
     * @param tracker the session tracker an auto-kill marks, or null
     * @param meters  where the loop and kill counters go, or null
     */
    public void setLoopCheck(com.dvarahq.gateway.core.mcp.task.McpTaskLoopCheck loops,
                             com.dvarahq.gateway.core.mcp.McpSessionTracker tracker,
                             io.micrometer.core.instrument.MeterRegistry meters) {
        this.loops = loops;
        this.sessionTracker = tracker;
        this.meters = meters;
    }

    /** Which sessions are killed and which tasks are cancelled, as this filter asks. */
    public McpSessionKills sessionKills() {
        return sessionKills;
    }

    /**
     * Where no approval step is installed, the rules that would hold a call. A task call (but
     * {@code tasks/cancel}) whose tool they hold is refused with {@value McpApprovalStepMissingFilter#CODE}. Ignored
     * once an approval step is set.
     */
    public void setHoldsWithoutApprovals(McpApprovalHolds holds) {
        this.holdsWithoutApprovals = holds;
    }

    /** The rules task calls are refused by where no approval step is installed; null where none. */
    public McpApprovalHolds holdsWithoutApprovals() {
        return holdsWithoutApprovals;
    }

    /** The approval step this filter checks task calls against; null where there is none. */
    public McpApprovals approvals() {
        return approvals;
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        String operation = request.getOperation();
        if (McpTasks.METHODS.contains(operation)) {
            return useTask(request, chain);
        }
        McpResponse response = chain.doFilter(request);
        if (McpTasks.AUGMENTED_METHODS.contains(operation) && response != null) {
            if (isTask(response)) {
                return created(request, response, chain);
            }
            if (refusedTask(response)) {
                Map<String, Object> payload = payload(request);
                payload.put("reason", SERVER_NOT_NEGOTIATED);
                record(request, REFUSED_EVENT, payload);
            }
        }
        return response;
    }

    private McpResponse useTask(McpRequest request, McpFilterChain chain) {
        String caller = McpTasks.ownerOf(request);
        if (request.getTaskOwner() == null || caller == null || !caller.equals(request.getTaskOwner())) {
            // A request that did not come through /mcp's task methods has no owner, and is not one either.
            Map<String, Object> payload = payload(request);
            payload.put("reason", request.getTaskOwner() == null ? McpTaskHandles.Problem.UNKNOWN_TASK.value()
                    : OTHER_OWNER);
            record(request, REFUSED_EVENT, payload);
            log.warn("MCP {} refused: the caller did not create the task (workspace {}, server {}, task {})",
                    request.getOperation(), request.getWorkspaceId(), request.getServerId(), request.getTaskRef());
            return notFound();
        }
        McpTaskHandles.Handle handle = request.getTaskHandle() != null
                ? handles.open(request.getTaskHandle(), request.getWorkspaceId()).handle() : null;
        McpTaskRecord seed = seed(request, handle);
        String reason = enforcedCancel(request, handle);
        if (reason != null) {
            return cancelled(request, chain, seed, reason);
        }
        McpTaskRegistry.Result charged = registry.apply(McpTaskRegistry.Mutation.charge(seed, maxCalls, now()));
        if (charged.available() && charged.record().cancelReason() != null) {
            // Cancelled by the gateway before, on this pod or another: the server has been told already.
            return answerCancelled(request, charged.record(), charged.record().cancelReason());
        }
        if (charged.exceeded()) {
            return cancelled(request, chain, seed, REASON_BUDGET);
        }
        McpResponse refusal = checkApproval(request, chain, handle, seed, charged);
        if (refusal != null) {
            return refusal;
        }
        if (loops != null && McpTasks.UPDATE.equals(request.getOperation())) {
            // The same answers sent again and again are a loop, judged across the task's whole life.
            com.dvarahq.gateway.core.mcp.task.McpTaskLoopCheck.Loop loop = loops.update(request);
            if (loop != null) {
                loopFound(request, loop, handle != null ? handle.sessionId() : null);
                if (loop.autoKill()) {
                    return cancelled(request, chain, seed, REASON_LOOP);
                }
                throw new com.dvarahq.core.exception.GatewayException(LOOP_DETECTED, loop.message());
            }
        }
        McpResponse response = chain.doFilter(request);
        if (response == null || response.getHttpStatus() >= 400 || response.getErrorCode() != null) {
            return response;
        }
        if (McpTasks.GET.equals(request.getOperation()) && response.getBody() != null
                && response.getBody().get("status") instanceof String status) {
            observed(request, seed, clean(status));
        }
        if (response.getBody() != null && request.getTaskHandle() != null) {
            // The caller is given back the id it sent, never the server's.
            Map<String, Object> body = new LinkedHashMap<>(response.getBody());
            if (body.containsKey("taskId")) {
                body.put("taskId", request.getTaskHandle());
                response.setBody(body);
            }
        }
        if (McpTasks.UPDATE.equals(request.getOperation())) {
            Map<String, Object> payload = payload(request);
            payload.put("input_response_keys", inputResponseKeys(request.getBody()));
            record(request, UPDATED_EVENT, payload);
        } else if (McpTasks.CANCEL.equals(request.getOperation())) {
            record(request, CANCEL_REQUESTED_EVENT, payload(request));
            revokeApproval(request, seed, REASON_OWNER_CANCELLED);
        }
        return response;
    }

    private McpResponse created(McpRequest request, McpResponse response, McpFilterChain chain) {
        Map<String, Object> body = response.getBody();
        String owner = McpTasks.ownerOf(request);
        String upstreamTaskId = body.get("taskId") instanceof String id && !id.isBlank() ? id : null;
        if (!handles.available() || owner == null || upstreamTaskId == null) {
            // Without a handle the caller could poll the server's own id, which is not bound to it. Refused.
            Map<String, Object> payload = payload(request);
            payload.put("reason", NOT_SEALABLE);
            record(request, REFUSED_EVENT, payload);
            String message = "The MCP server answered with a task the gateway cannot carry"
                    + (upstreamTaskId == null ? ": it has no taskId." : ".");
            return McpResponse.builder()
                    .httpStatus(502)
                    .body(Map.of("error", Map.of("message", message, "type", "mcp_error",
                            "code", NOT_CARRIED.toLowerCase())))
                    .latencyMs(response.getLatencyMs()).responseBytes(response.getResponseBytes())
                    .errorCode(NOT_CARRIED).errorMessage(message)
                    .build();
        }
        long now = now();
        McpTaskApproval approval = boundApproval(request, body, now);
        String handle = handles.seal(request.getWorkspaceId(), request.getServerId(), upstreamTaskId, owner,
                request.getSessionId(), request.getToolName(), approval);
        Map<String, Object> rewritten = new LinkedHashMap<>(body);
        rewritten.put("taskId", handle);
        response.setBody(rewritten);
        request.setTaskRef(McpTaskHandles.ref(request.getServerId(), upstreamTaskId));
        // A reviewer's approval is bound in its row first. Only a row this task bound is trusted by the
        // registry; a row bound to another task (a replayed approval) or not reached is checked again on the next call.
        boolean stored = approval != null && approvals != null
                && approvals.bindTask(request.getWorkspaceId(), request.getTaskRef(), approval);
        String boundId = approval != null && (stored || !approval.byReviewer()) ? approval.approvalId() : null;
        registry.apply(McpTaskRegistry.Mutation.register(new McpTaskRecord(request.getWorkspaceId(),
                request.getTaskRef(), request.getServerId(), owner, blankToNull(request.getSessionId()),
                request.getToolName(), handle, body.get("status") instanceof String s ? clean(s) : "working", now, now,
                now + handles.maxAge().toMillis(), 0, null, boundId, null)));
        Map<String, Object> payload = payload(request);
        if (body.get("status") instanceof String status) {
            payload.put("status", clean(status));
        }
        if (body.get("ttlMs") instanceof Number ttl) {
            payload.put("ttl_ms", ttl.longValue());
        }
        payload.put("handle_max_age_seconds", handles.maxAge().toSeconds());
        record(request, CREATED_EVENT, payload);
        if (approval != null) {
            Map<String, Object> bound = approvalPayload(request, approval);
            bound.put("expires_at", java.time.Instant.ofEpochMilli(approval.expiresAtMillis()).toString());
            bound.put("stored", stored);
            record(request, APPROVAL_BOUND_EVENT, bound);
        }
        if (loops != null) {
            creationLoop(request, response, chain, owner, upstreamTaskId, handle, now);
        }
        return response;
    }

    /**
     * The task just created is judged against the tasks the same caller created before. A loop is recorded.
     * With auto-kill on, the new task is cancelled as an enforcement action and its session killed, and the caller is
     * given the task as cancelled. Without it the task goes back as it is: the server has already started it, and a
     * refusal would leave it running where the caller cannot reach it.
     */
    private void creationLoop(McpRequest request, McpResponse response, McpFilterChain chain, String owner,
                              String upstreamTaskId, String handle, long now) {
        Object arguments = request.getBody() != null ? request.getBody().get("arguments") : null;
        com.dvarahq.gateway.core.mcp.task.McpTaskLoopCheck.Loop loop = loops.created(request, owner,
                McpTaskApproval.hashArguments(arguments));
        if (loop == null) {
            return;
        }
        loopFound(request, loop, blankToNull(request.getSessionId()));
        if (!loop.autoKill()) {
            return;
        }
        McpTaskRecord seed = new McpTaskRecord(request.getWorkspaceId(), request.getTaskRef(), request.getServerId(),
                owner, blankToNull(request.getSessionId()), request.getToolName(), handle, "working", now, now,
                now + handles.maxAge().toMillis(), 0, null);
        Map<String, Object> body = request.getBody();
        boolean checked = request.isTaskApprovalChecked();
        request.setBody(Map.of("taskId", upstreamTaskId));   // what tellServer sends the server
        request.setTaskApprovalChecked(true);                // stopping work needs no approval
        try {
            cancelled(request, chain, seed, REASON_LOOP);
        } finally {
            request.setBody(body);
            request.setTaskApprovalChecked(checked);
        }
        Map<String, Object> cancelled = new LinkedHashMap<>(response.getBody());
        cancelled.put("status", "cancelled");
        cancelled.put("statusMessage", cancelMessage(REASON_LOOP));
        response.setBody(cancelled);
    }

    /**
     * Records a loop in a task's life as {@value #LOOP_EVENT}, the event a session's loop is recorded as, with
     * the task's reference and the scope it was found in. With auto-kill on, the session the task was created in is
     * killed through {@link McpSessionKills}: on this gateway by default, and on every plane and every gateway where
     * the installed kills reach that far, as a session's own loop kills it.
     */
    private void loopFound(McpRequest request, com.dvarahq.gateway.core.mcp.task.McpTaskLoopCheck.Loop loop,
                           String taskSession) {
        String session = taskSession != null ? taskSession : blankToNull(request.getSessionId());
        log.warn("Agent loop detected in MCP task {} (workspace {}, scope {}): {}", request.getTaskRef(),
                request.getWorkspaceId(), loop.scope(), loop.message());
        Map<String, Object> payload = payload(request);
        payload.put("loop_type", loop.loopType());
        payload.put("scope", loop.scope());
        payload.put("session_id", session);
        if (request.getToolName() == null && request.getTaskToolName() != null) {
            payload.put("tool_name", request.getTaskToolName());
        }
        payload.put("message", loop.message());
        payload.put("auto_kill", loop.autoKill());
        record(request, LOOP_EVENT, payload);
        com.dvarahq.gateway.agentic.metrics.AgenticMetrics.loopDetected(meters, request.getWorkspaceId(),
                loop.loopType());
        if (loop.autoKill() && session != null) {
            sessionKills.kill(request.getWorkspaceId(), session);
            if (sessionTracker != null) {
                sessionTracker.killSession(request.getWorkspaceId(), session);
            }
            com.dvarahq.gateway.agentic.metrics.AgenticMetrics.sessionKilled(meters, request.getWorkspaceId());
            log.info("Auto-killed session {} after a loop in MCP task {}", session, request.getTaskRef());
        }
    }

    /**
     * The approval the call that created this task was allowed under, ending at the earliest of the task id's
     * age limit, the task's first {@code ttlMs} and {@code dvara.mcp-gateway.agentic.approval.task-max-age}. A later,
     * longer {@code ttlMs} does not extend it: the approval was given for the task as it was created. {@code null}
     * when the call needed no approval.
     */
    private McpTaskApproval boundApproval(McpRequest request, Map<String, Object> body, long now) {
        McpTaskApproval approval = request.getTaskApproval();
        if (approval == null || approval.approvalId() == null) {
            return null;
        }
        long end = Math.min(now + handles.maxAge().toMillis(), now + approvalMaxAge.toMillis());
        if (body.get("ttlMs") instanceof Number ttl && ttl.longValue() > 0) {
            end = Math.min(end, now + ttl.longValue());
        }
        return approval.endingAt(end);
    }

    /**
     * Checks a task call against the approval its task runs under. {@code null} when the call may go on; else
     * the answer to give. {@code tasks/cancel} always goes on: it only stops work.
     *
     * <ul>
     *   <li>A task with no approval, whose tool or server now needs one, is refused: the approval cannot be found.</li>
     *   <li>An approval past its end cancels the task, as a used budget does.</li>
     *   <li>The registry record says which approval is bound. When it has none (every gateway stopped, or the
     *       registry did not answer), the approval store is asked; if it cannot be reached, the call is refused.</li>
     *   <li>After the owner cancelled the task, {@code tasks/update} is refused; {@code tasks/get} may still read it.</li>
     * </ul>
     */
    private McpResponse checkApproval(McpRequest request, McpFilterChain chain, McpTaskHandles.Handle handle,
                                      McpTaskRecord seed, McpTaskRegistry.Result charged) {
        if (approvals == null && handle != null && holdsWithoutApprovals != null) {
            return refusedWithoutApprovals(request, handle);
        }
        if (approvals == null || handle == null) {
            return null;   // the approval gate checks the call as it checks any call
        }
        request.setTaskApprovalChecked(true);
        if (McpTasks.CANCEL.equals(request.getOperation())) {
            return null;
        }
        McpTaskApproval approval = handle.approval();
        if (approval == null) {
            Boolean required = approvalRequired(request, handle);
            if (required == null) {
                approvalRefused(request, null, "approval_unavailable");
                return refusal(503, APPROVAL_UNAVAILABLE,
                        "The gateway could not check whether this task needs approval.");
            }
            if (required) {
                approvalRefused(request, null, "approval_not_bound");
                return refusal(403, APPROVAL_NOT_BOUND,
                        "This task's tool needs approval, and no approval covers this task.");
            }
            return null;
        }
        if (now() >= approval.expiresAtMillis()) {
            return cancelled(request, chain, seed, REASON_APPROVAL_EXPIRED);
        }
        McpTaskRecord record = charged.available() ? charged.record() : null;
        String source = "registry";
        if (record == null || record.approvalId() == null) {
            McpApprovals.TaskBindingCheck check = approvals.checkTaskBinding(request.getWorkspaceId(),
                    request.getTaskRef(), approval);
            switch (check) {
                case BOUND -> {
                    McpTaskRegistry.Result bound = registry.apply(McpTaskRegistry.Mutation.bindApproval(
                            seed.withApproval(approval.approvalId()), now()));
                    record = bound.available() ? bound.record() : null;
                    source = "approval_store";
                }
                case REVOKED -> {
                    return cancelled(request, chain, seed, REASON_APPROVAL_REVOKED);
                }
                case UNAVAILABLE -> {
                    approvalRefused(request, approval, "approval_unavailable");
                    return refusal(503, APPROVAL_UNAVAILABLE,
                            "The gateway could not check the approval this task runs under. Try again.");
                }
                default -> {
                    approvalRefused(request, approval, "approval_not_bound");
                    return refusal(403, APPROVAL_NOT_BOUND,
                            "The approval this task names does not cover it.");
                }
            }
        }
        if (record != null && record.approvalId() != null && !record.approvalId().equals(approval.approvalId())) {
            approvalRefused(request, approval, "approval_not_bound");
            return refusal(403, APPROVAL_NOT_BOUND,
                    "The approval this task names does not cover it.");
        }
        if (record != null && record.approvalRevoked() != null && McpTasks.UPDATE.equals(request.getOperation())) {
            approvalRefused(request, approval, "approval_revoked");
            return refusal(409, APPROVAL_REVOKED,
                    "This task was cancelled, so its approval no longer covers an update.");
        }
        Map<String, Object> used = approvalPayload(request, approval);
        used.put("source", source);
        record(request, APPROVAL_USED_EVENT, used);
        return null;
    }

    /**
     * No approval step is installed. A task call whose tool the rules hold now is refused, never run: nobody
     * could have approved the call that created the task. {@code tasks/cancel} goes on; it only stops work.
     */
    private McpResponse refusedWithoutApprovals(McpRequest request, McpTaskHandles.Handle handle) {
        request.setTaskApprovalChecked(true);
        if (McpTasks.CANCEL.equals(request.getOperation())) {
            return null;
        }
        java.util.Set<String> matched;
        try {
            matched = holdsWithoutApprovals.ofTool(request.getWorkspaceId(), handle.serverId(),
                    taskServer(request.getWorkspaceId(), handle.serverId()), handle.toolName());
        } catch (RuntimeException e) {
            log.warn("Could not read the approval rules for MCP task {} in workspace {}: {}", request.getTaskRef(),
                    request.getWorkspaceId(), e.toString());
            approvalRefused(request, null, "approval_unavailable");
            return refusal(503, APPROVAL_UNAVAILABLE, "The gateway could not check whether this task needs approval.");
        }
        if (matched.isEmpty()) {
            return null;
        }
        approvalRefused(request, null, REASON_APPROVAL_NOT_INSTALLED);
        McpApprovalStepMissingFilter.record(auditWriter, request, matched);
        return refusal(403, McpApprovalStepMissingFilter.CODE, "This task's tool needs a person's approval, but this "
                + "gateway has no approval step installed.");
    }

    /**
     * Whether the workspace's approval rules cover the task's tool and server now; {@code null} when they could not be
     * read. The gate is asked as a call asks it, with the server and its synced catalog, so the destructive
     * switch does not take a read-only tool for one missing from the catalog.
     */
    private Boolean approvalRequired(McpRequest request, McpTaskHandles.Handle handle) {
        try {
            return approvals.required(request.getWorkspaceId(), handle.serverId(),
                    taskServer(request.getWorkspaceId(), handle.serverId()), handle.toolName(), request.getSessionId());
        } catch (RuntimeException e) {
            log.warn("Could not read the approval rules for MCP task {} in workspace {}: {}", request.getTaskRef(),
                    request.getWorkspaceId(), e.toString());
            return null;
        }
    }

    /**
     * The task's server, or null when it cannot be found. A lookup that fails is logged and leaves the server out:
     * the gate then decides as it did and a destructive switch holds the tool as one it cannot find.
     */
    private com.dvarahq.gateway.core.mcp.McpServer taskServer(String workspaceId, String serverId) {
        if (servers == null || workspaceId == null || serverId == null) {
            return null;
        }
        try {
            return servers.apply(serverId, workspaceId).orElse(null);
        } catch (RuntimeException e) {
            log.warn("Could not read MCP server {} in workspace {} for a task's approval check: {}", serverId,
                    workspaceId, e.toString());
            return null;
        }
    }

    /** Records a task call the task's approval does not cover. */
    private void approvalRefused(McpRequest request, McpTaskApproval approval, String reason) {
        Map<String, Object> payload = payload(request);
        payload.put("reason", reason);
        if (approval != null) {
            payload.put("approval_id", approval.approvalId());
        }
        record(request, REFUSED_EVENT, payload);
        log.warn("MCP {} refused on task {} in workspace {}: {}", request.getOperation(), request.getTaskRef(),
                request.getWorkspaceId(), reason);
    }

    private static McpResponse refusal(int status, String code, String message) {
        return McpResponse.builder()
                .httpStatus(status)
                .body(Map.of("error", Map.of("message", message, "type", "mcp_error", "code", code.toLowerCase())))
                .errorCode(code).errorMessage(message)
                .build();
    }

    /**
     * The task was cancelled, so its approval no longer covers it: marked in the registry, and in the approval
     * store, and recorded once across the gateways.
     */
    private void revokeApproval(McpRequest request, McpTaskRecord seed, String reason) {
        McpTaskApproval approval = request.getTaskApproval();
        if (approval == null || approval.approvalId() == null) {
            return;
        }
        McpTaskRegistry.Result result = registry.apply(McpTaskRegistry.Mutation.revokeApproval(seed, reason, now()));
        if (result.available() && !result.first()) {
            return;   // revoked before, on this gateway or another
        }
        if (approvals != null) {
            approvals.revokeTask(request.getWorkspaceId(), request.getTaskRef(), approval, reason);
        }
        Map<String, Object> payload = approvalPayload(request, approval);
        payload.put("reason", reason);
        record(request, REASON_APPROVAL_EXPIRED.equals(reason) ? APPROVAL_EXPIRED_EVENT : APPROVAL_REVOKED_EVENT,
                payload);
    }

    private Map<String, Object> approvalPayload(McpRequest request, McpTaskApproval approval) {
        Map<String, Object> payload = payload(request);
        payload.put("approval_id", approval.approvalId());
        payload.put("decision", approval.decision());
        return payload;
    }

    /**
     * Why the gateway must cancel the task, from what {@link McpSessionKills} holds in memory: an operator cancelled
     * the task,
     * or the session it was created in was killed. {@code null} when neither.
     */
    private String enforcedCancel(McpRequest request, McpTaskHandles.Handle handle) {
        String workspaceId = request.getWorkspaceId();
        if (request.getTaskRef() != null && sessionKills.isTaskCancelled(workspaceId, request.getTaskRef())) {
            return REASON_ADMIN;
        }
        if (handle != null && handle.sessionId() != null
                && sessionKills.isKilled(workspaceId, handle.sessionId())) {
            return REASON_SESSION_KILLED;
        }
        return null;
    }

    /**
     * Cancels the task as an enforcement action: marks it in the registry, records it and sends the server
     * {@code tasks/cancel} once, then answers the caller as for a cancelled task.
     */
    private McpResponse cancelled(McpRequest request, McpFilterChain chain, McpTaskRecord seed, String reason) {
        McpTaskRegistry.Result result = registry.apply(McpTaskRegistry.Mutation.cancel(seed, reason, now()));
        McpTaskRecord record = result.available() ? result.record() : seed;
        String why = record.cancelReason() != null ? record.cancelReason() : reason;
        if (!result.available() || result.first()) {
            Map<String, Object> payload = payload(request);
            payload.put("reason", why);
            payload.put("calls", record.calls());
            record(request, CANCELLED_EVENT, payload);
            log.info("MCP task {} in workspace {} cancelled by the gateway: {}", request.getTaskRef(),
                    request.getWorkspaceId(), why);
            tellServer(request, chain);
            revokeApproval(request, seed, why);
        }
        if (result.changed()) {
            statusChanged(request, result.previousStatus(), "cancelled");
        }
        return answerCancelled(request, record, why);
    }

    /**
     * Sends the server {@code tasks/cancel} through the rest of the chain, as the caller. Cancellation is cooperative
     * ("the server decides whether and when to honor it"), so the outcome only goes to the log. The session id is
     * left off: a killed session's own calls are refused, and this one is the gateway stopping its work.
     */
    private void tellServer(McpRequest request, McpFilterChain chain) {
        String operation = request.getOperation();
        Map<String, Object> body = request.getBody();
        String sessionId = request.getSessionId();
        boolean relayable = request.isInputRequestsRelayable();
        Map<String, Object> cancel = new LinkedHashMap<>();
        if (body != null && body.get("taskId") != null) {
            cancel.put("taskId", body.get("taskId"));
        }
        request.setOperation(McpTasks.CANCEL);
        request.setBody(cancel);
        request.setSessionId(null);
        request.setInputRequestsRelayable(false);
        try {
            McpResponse answer = chain.doFilter(request);
            log.info("tasks/cancel for MCP task {} answered {}", request.getTaskRef(),
                    answer == null ? "nothing" : answer.getErrorCode() != null ? answer.getErrorCode()
                            : String.valueOf(answer.getHttpStatus()));
        } catch (RuntimeException e) {
            log.info("tasks/cancel for MCP task {} was not sent: {}", request.getTaskRef(), e.getMessage());
        } finally {
            request.setOperation(operation);
            request.setBody(body);
            request.setSessionId(sessionId);
            request.setInputRequestsRelayable(relayable);
        }
    }

    /**
     * The answer to a call on a task the gateway cancelled. {@code tasks/get} gets the task as cancelled, the shape the
     * extension gives a cancelled task, with a {@code statusMessage} that says why; {@code tasks/cancel} its empty
     * acknowledgment; {@code tasks/update} an error.
     */
    private McpResponse answerCancelled(McpRequest request, McpTaskRecord record, String reason) {
        String message = cancelMessage(reason);
        if (McpTasks.UPDATE.equals(request.getOperation())) {
            String error = "Task has been cancelled. " + message;
            return McpResponse.builder()
                    .httpStatus(409)
                    .body(Map.of("error", Map.of("message", error, "type", "mcp_error",
                            "code", TASK_CANCELLED.toLowerCase())))
                    .errorCode(TASK_CANCELLED).errorMessage(error)
                    .build();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("resultType", "complete");
        if (McpTasks.GET.equals(request.getOperation())) {
            long now = now();
            body.put("taskId", request.getTaskHandle());
            body.put("status", "cancelled");
            body.put("statusMessage", message);
            body.put("createdAt", java.time.Instant.ofEpochMilli(
                    record.createdAtMillis() > 0 ? record.createdAtMillis() : now).toString());
            body.put("lastUpdatedAt", java.time.Instant.ofEpochMilli(
                    record.statusAtMillis() > 0 ? record.statusAtMillis() : now).toString());
            body.put("ttlMs", null);
        }
        return McpResponse.builder().httpStatus(200).body(body).latencyMs(0).responseBytes(0).build();
    }

    private String cancelMessage(String reason) {
        return switch (reason) {
            case REASON_SESSION_KILLED -> "Cancelled by the gateway: the session that created this task was killed.";
            case REASON_ADMIN -> "Cancelled by the gateway: an administrator cancelled this task.";
            case REASON_BUDGET -> "Cancelled by the gateway: the task used its " + maxCalls + " calls.";
            case REASON_APPROVAL_EXPIRED -> "Cancelled by the gateway: the approval this task ran under has ended.";
            case REASON_APPROVAL_REVOKED -> "Cancelled by the gateway: the approval this task ran under was withdrawn.";
            case REASON_LOOP -> "Cancelled by the gateway: a loop was detected.";
            default -> "Cancelled by the gateway.";
        };
    }

    /** Records the status a {@code tasks/get} answer shows, when it is new. */
    private void observed(McpRequest request, McpTaskRecord seed, String status) {
        McpTaskRegistry.Result result = registry.apply(McpTaskRegistry.Mutation.observe(seed, status, now()));
        if (result.changed()) {
            statusChanged(request, result.previousStatus(), status);
        }
    }

    private void statusChanged(McpRequest request, String from, String to) {
        Map<String, Object> payload = payload(request);
        payload.put("from", from);
        payload.put("to", to);
        record(request, STATUS_CHANGED_EVENT, payload);
    }

    /** The record to start from when the registry has none: what the handle says. */
    private McpTaskRecord seed(McpRequest request, McpTaskHandles.Handle handle) {
        long now = now();
        long expires = handle != null ? handle.expiresAt().toEpochMilli() : now + handles.maxAge().toMillis();
        long created = handle != null ? expires - handles.maxAge().toMillis() : now;
        return new McpTaskRecord(request.getWorkspaceId(), request.getTaskRef(), request.getServerId(),
                request.getTaskOwner(), handle != null ? handle.sessionId() : null, null, request.getTaskHandle(),
                McpTaskRecord.UNKNOWN, created, now, expires, 0, null);
    }

    private long now() {
        return clock.millis();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static boolean isTask(McpResponse response) {
        return response.getHttpStatus() < 400 && response.getErrorCode() == null && response.getBody() != null
                && McpTasks.RESULT_TYPE.equals(response.getBody().get("resultType"));
    }

    /** The connector's refusal of a result type the call did not negotiate, when that type is a task. */
    private static boolean refusedTask(McpResponse response) {
        return response.getBody() != null && response.getBody().get("error") instanceof Map<?, ?> error
                && McpTasks.RESULT_TYPE.equals(error.get("result_type"));
    }

    private static List<String> inputResponseKeys(Map<String, Object> body) {
        List<String> keys = new ArrayList<>();
        if (body != null && body.get("inputResponses") instanceof Map<?, ?> responses) {
            for (Object key : responses.keySet()) {
                if (keys.size() == MAX_KEYS) {
                    break;
                }
                keys.add(clean(String.valueOf(key)));
            }
        }
        return keys;
    }

    private static McpResponse notFound() {
        // The extension's own words for a task that does not exist; the same for one the caller may not use.
        String message = "Failed to retrieve task: Task not found";
        return McpResponse.builder()
                .httpStatus(404)
                .body(Map.of("error", Map.of("message", message, "type", "mcp_error",
                        "code", NOT_FOUND.toLowerCase())))
                .errorCode(NOT_FOUND).errorMessage(message)
                .build();
    }

    private Map<String, Object> payload(McpRequest request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("server_id", request.getServerId());
        payload.put("operation", request.getOperation());
        if (request.getToolName() != null) {
            payload.put("tool_name", request.getToolName());
        }
        if (request.getTaskRef() != null) {
            payload.put("task_ref", request.getTaskRef());
        }
        if (request.getApiKeyId() != null) {
            payload.put("api_key_id", request.getApiKeyId());
        }
        if (request.getAuthMethod() != null) {
            payload.put("auth_method", request.getAuthMethod());
        }
        if (request.getTraceId() != null) {
            payload.put("trace_id", request.getTraceId());
        }
        return payload;
    }

    private void record(McpRequest request, String event, Map<String, Object> payload) {
        if (auditWriter == null) {
            return;
        }
        try {
            auditWriter.write(new AuditEvent(Ids.newId(), clock.instant(), request.getWorkspaceId(), event, payload));
        } catch (Exception e) {
            // A failed audit write does not fail the call.
            log.warn("Failed to write {} audit event: {}", event, e.getMessage());
        }
    }

    /** Server- or caller-supplied text: no control characters, at most 200 characters. */
    static String clean(String value) {
        String c = value.replaceAll("\\p{Cntrl}", "_");
        return c.length() > 200 ? c.substring(0, 200) : c;
    }

    @Override
    public int order() {
        // Just after authentication (100), which names the caller; before the rate limit (200) counts the call.
        return 110;
    }
}
