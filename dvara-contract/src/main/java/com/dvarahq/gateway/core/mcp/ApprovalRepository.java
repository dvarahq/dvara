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

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Storage for MCP human-approval requests. Behind this interface sits an in-memory map (one pod, or
 * tests), a shared JDBC table (durable + cross-pod), or, on a pod serving from the signed bundle, the
 * control plane over {@code /internal}. Moving the approval
 * state here is what lets an approval raised on one pod be listed + resolved from another process
 * (the control plane), and lets a pod's blocked {@code awaitDecision} be released by a decision written
 * elsewhere.
 *
 * <p>Workspace-scoped: JDBC queries filter by {@code workspace_id} where applicable (app-layer isolation,
 * no RLS). The blocking wait never holds a connection — {@code DurableApprovalGate} polls
 * {@link #getStatus} on a short interval (each poll borrows + returns a pooled connection), honoring
 * the pooler-agnostic invariant from that change.</p>
 */
public interface ApprovalRepository {

    /** Records a new PENDING approval — visible to {@link #listPending} on every pod. */
    void registerPending(PendingApproval pending);

    /**
     * Applies a terminal decision to a still-PENDING approval. {@code action} is {@code approve} /
     * {@code deny} / {@code timeout}. Returns {@code true} iff THIS call transitioned it (it was still
     * pending) — first-writer-wins across concurrent operators and the timeout race.
     *
     * <p>{@code timeout} parks an approval registered with a {@link PendingApproval#getParkMaxAgeSeconds()
     * park age} (status PARKED) instead of closing it. {@code approve} and {@code deny} also decide a PARKED approval
     * that has not expired: that is how a person decides it later.
     */
    boolean recordDecision(String eventId, String action, String actor);

    /** The current status of an approval, if it exists. */
    Optional<ApprovalStatus> getStatus(String eventId);

    /**
     * The workspace an approval belongs to, so {@code /internal} can refuse a pod from another region
     * (Q3-06-13). Empty when the row does not exist, or where the store cannot say.
     */
    default Optional<String> workspaceOf(String eventId) {
        return Optional.empty();
    }

    /**
     * The approval with this event id while it is still pending (Q3-02-10). A webhook approve or deny link names
     * one event; checking whose it is must not need {@link #listPending}, which a data-plane pod cannot run.
     */
    default Optional<PendingApproval> findPending(String eventId) {
        if (eventId == null) {
            return Optional.empty();
        }
        return listPending().stream().filter(p -> eventId.equals(p.getEventId())).findFirst();
    }

    /**
     * binds a decided approval to the MCP task its call created. One approval binds one task: the row is bound
     * only while it is approved (or timed out to the default action) and names no task yet. {@code true} when this
     * call bound it. A store that cannot bind answers {@code false}; the binding then lives in the task's id and the
     * task registry only.
     */
    default boolean bindTask(String eventId, String workspaceId, String taskRef, String argumentsHash,
                             Instant expiresAt) {
        return false;
    }

    /**
     * the task an approval is bound to, if any. Empty when the approval does not exist or names no task.
     * Throws when the store cannot be reached, so "could not ask" is never read as "not bound".
     */
    default Optional<TaskBinding> findTaskBinding(String eventId) {
        return Optional.empty();
    }

    /**
     * marks the approval's task binding revoked, for {@code reason}. {@code true} when this call revoked it.
     * Revoking an approval that is revoked already, or bound to no task, changes nothing.
     */
    default boolean revokeTaskBinding(String eventId, String reason) {
        return false;
    }

    /**
     * revokes every approval bound to this task (a cancel from the control plane names the task, not the approval). The
     * number revoked.
     */
    default int revokeTaskBindings(String workspaceId, String taskRef, String reason) {
        return 0;
    }

    /**
     * Pending (not-yet-decided, not-expired) approvals, and parked ones that have not expired: they are
     * still waiting for a person. A parked one has {@link PendingApproval#getParkedAt()} set.
     */
    List<PendingApproval> listPending();

    /** Terminal decisions, newest first, up to {@code limit}. */
    List<ApprovalDecisionRecord> getHistory(int limit);

    /** Count of pending approvals; parked ones count too, so the pending cap includes them. */
    int pendingCount();

    /**
     * Transitions PENDING approvals past their expiry to TIMEOUT (orphan sweep), or to PARKED when they were registered
     * with a park age, and PARKED approvals past their age limit to EXPIRED. Returns count swept.
     */
    int sweepExpired(Instant now);

    /**
     * the parked approval of this call, for a retry of a call that was parked. The newest of this workspace's
     * approvals with this {@code callKey} that is still PARKED, or was parked and then denied after
     * {@code decidedAfter}, or was parked and then approved after {@code decidedAfter} and not used yet. An approved one
     * is marked used by this call (one use), atomically: when two retries race, one wins and the other gets nothing.
     * Empty when there is none, or where the store cannot say.
     */
    default Optional<ParkedCall> claimParkedCall(String workspaceId, String callKey, Instant decidedAfter) {
        return Optional.empty();
    }

    /**
     * what {@link #claimParkedCall} found. {@code status} is APPROVED (claimed for this retry), DENIED or PARKED
     * (nobody has decided yet).
     */
    record ParkedCall(String eventId, String status) {
        public boolean approved() {
            return "APPROVED".equals(status);
        }

        public boolean denied() {
            return "DENIED".equals(status);
        }

        public boolean parked() {
            return "PARKED".equals(status);
        }
    }

    /**
     * Status of an approval: {@code status} is {@code PENDING} / {@code APPROVED} / {@code DENIED} /
     * {@code TIMEOUT}; {@code action} is the recorded decision ({@code approve}/{@code deny}/
     * {@code timeout}) or {@code null} while still pending.
     */
    /**
     * an approval bound to an MCP task.
     *
     * @param eventId       the approval
     * @param workspaceId   its workspace
     * @param status        {@code APPROVED} or {@code TIMEOUT}
     * @param taskRef       the task it covers
     * @param argumentsHash the hash of the call's arguments it was bound with
     * @param expiresAt     when it stops covering the task
     * @param revokedReason why it was revoked, or {@code null}
     */
    record TaskBinding(String eventId, String workspaceId, String status, String taskRef, String argumentsHash,
                       Instant expiresAt, String revokedReason) {
    }

    record ApprovalStatus(String status, String action) {
        public boolean pending() {
            return "PENDING".equals(status);
        }

        /** nobody decided in time; the approval waits in the queue for a later decision. */
        public boolean parked() {
            return "PARKED".equals(status);
        }

        public boolean timedOut() {
            return "TIMEOUT".equals(status);
        }
    }
}