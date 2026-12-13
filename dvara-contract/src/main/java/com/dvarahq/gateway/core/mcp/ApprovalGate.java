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
package com.dvarahq.gateway.core.mcp;

import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * Evaluates whether an MCP request requires human approval and manages the approval lifecycle.
 */
public interface ApprovalGate {

    ApprovalGateResult evaluate(McpRequest request);

    void recordDecision(String eventId, String action);

    /**
     * Record a decision together with <b>who made it</b>.
     *
     * <p>The two-argument form drops the actor on the floor: {@code mcp_approvals.decided_by} came
     * back NULL for every Console and Portal decision, so the queue could say a destructive tool
     * call had been approved and never say by whom — the one question human-in-the-loop approval
     * exists to answer. The repository underneath has always taken an actor; only the gate did not
     * pass one.
     *
     * <p>Defaulted rather than added to the contract so third-party implementations keep compiling;
     * every implementation that can record an actor overrides it.
     */
    /**
     * @return {@code false} when nothing changed because the approval was no longer pending — already
     *         decided or timed out. Gates that cannot tell report {@code true}.
     */
    default boolean recordDecision(String eventId, String action, String actor) {
        recordDecision(eventId, action);
        return true;
    }

    Optional<String> awaitDecision(String eventId, long timeoutSeconds);

    /**
     * What {@link #awaitDecision(String, long, java.util.function.BooleanSupplier)} answers when the held call's
     * session was killed during the wait.
     */
    String SESSION_KILLED = "session_killed";

    /**
     * What {@link #awaitDecision} answers when nobody decided in time and the approval was parked: the call
     * does not run, the caller is told it waits for a person, and the approval stays in the queue.
     */
    String PARKED = "parked";

    /**
     * Before holding a call, the parked approval of the same call, if any: approved later (this retry runs, and
     * the approval is used up), denied later (refused at once) or still parked (answered parked again, with no new
     * hold). Empty when there is none or the store cannot say: the call is then held as a new one.
     */
    default Optional<ApprovalRepository.ParkedCall> claimParkedCall(McpRequest request) {
        return Optional.empty();
    }

    /**
     * As {@link #awaitDecision(String, long)}, and also asks {@code killed} each time it polls the row: once it
     * answers true the approval is denied and this returns {@link #SESSION_KILLED}, instead of holding a killed
     * session's call for the rest of the timeout. A gate that cannot check waits as before.
     */
    default Optional<String> awaitDecision(String eventId, long timeoutSeconds,
                                           java.util.function.BooleanSupplier killed) {
        return awaitDecision(eventId, timeoutSeconds);
    }

    default void registerPending(String eventId, McpRequest request,
                                  ApprovalGateResult result, int timeoutSeconds) {
    }

    default int resolveTimeout(String workspaceId) {
        return 300;
    }

    default List<PendingApproval> listPending() {
        return Collections.emptyList();
    }

    default List<ApprovalDecisionRecord> getHistory(int limit) {
        return Collections.emptyList();
    }

    default int pendingCount() {
        return 0;
    }

    /** What the approval store says about an approval bound to an MCP task. */
    enum TaskBindingCheck {
        /** The approval covers this task. */
        BOUND,
        /** It covered this task, and was revoked. */
        REVOKED,
        /** It does not cover this task: not found, another task, other arguments, not approved, or past its end. */
        NOT_BOUND,
        /** The store could not be asked. */
        UNAVAILABLE
    }

    /**
     * Binds the approval a {@code tools/call} was allowed under to the task the call created, in the approval
     * store. {@code true} when the store recorded it. A gate with no store answers {@code false}.
     */
    default boolean bindTask(String workspaceId, String taskRef,
                             com.dvarahq.gateway.core.mcp.task.McpTaskApproval approval) {
        return false;
    }

    /**
     * Whether {@code approval} still covers the task {@code taskRef}, as the approval store says. Asked when the
     * task registry has lost the binding (every gateway stopped). A gate that cannot tell answers
     * {@link TaskBindingCheck#UNAVAILABLE}, and the call is refused.
     */
    default TaskBindingCheck checkTaskBinding(String workspaceId, String taskRef,
                                              com.dvarahq.gateway.core.mcp.task.McpTaskApproval approval) {
        return TaskBindingCheck.UNAVAILABLE;
    }

    /** Marks the approval's binding to the task revoked in the approval store. Best effort; never throws. */
    default void revokeTask(String workspaceId, String taskRef,
                            com.dvarahq.gateway.core.mcp.task.McpTaskApproval approval, String reason) {
    }

    /**
     * The pending approval with this event id, if one is waiting.
     *
     * <p>What a caller holding only an event id needs in order to check whose approval it is before
     * deciding it. Defaulted over {@link #listPending()}, which is bounded by the pending cap.
     */
    default Optional<PendingApproval> findPending(String eventId) {
        if (eventId == null) {
            return Optional.empty();
        }
        return listPending().stream().filter(p -> eventId.equals(p.getEventId())).findFirst();
    }
}