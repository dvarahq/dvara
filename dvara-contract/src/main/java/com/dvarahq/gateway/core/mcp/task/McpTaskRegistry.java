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
package com.dvarahq.gateway.core.mcp.task;

import java.io.Serializable;
import java.util.Optional;

/**
 * Where the gateway keeps what it knows about MCP tasks: status, calls made, and whether it cancelled one.
 *
 * <p>The gateway has no database. On gateways in a cluster the registry is a cache every gateway shares,
 * with one backup, so a record outlives the restart of any one gateway. A gateway with no cluster keeps it in its own
 * memory. When every gateway stops at once the records are gone; the sealed task id still works, because it needs no
 * state, and a record is made again from it on the next call. The audit chain, shipped to the control plane, keeps every
 * call and status change either way.
 *
 * <p>Every change is one {@link Mutation}, applied atomically to the record under its key: two gateways never both
 * see one status change as new. A registry that cannot answer in time answers {@link Result#unavailable()}, and the
 * caller goes on as if it had no registry.
 */
public interface McpTaskRegistry {

    /** What a mutation does. */
    enum Kind {
        /** Adds the seed if there is no record. */
        REGISTER,
        /** Records the status the gateway just saw; {@code changed} says whether it is new. */
        OBSERVE,
        /** Counts one call, unless the task has made {@code limit} calls already ({@code exceeded}). */
        CHARGE,
        /** Marks the task cancelled by the gateway; {@code first} says whether this call did it. */
        CANCEL,
        /**
         * Binds the approval in the seed's {@code approvalId} to the task, if none is bound; {@code first} says
         * whether this call did it. A record bound to another approval keeps it: the caller compares.
         */
        BIND_APPROVAL,
        /** Marks the task's approval revoked; {@code first} says whether this call did it. */
        REVOKE_APPROVAL
    }

    /**
     * One change to a task's record.
     *
     * @param seed      the record to start from when there is none (a new task, or one the registry lost)
     * @param status    {@link Kind#OBSERVE}: the status seen
     * @param limit     {@link Kind#CHARGE}: the most calls one task may make
     * @param reason    {@link Kind#CANCEL}: why the gateway cancelled it; {@link Kind#REVOKE_APPROVAL}: why the
     *                  approval was revoked
     * @param nowMillis the time of the change
     */
    record Mutation(Kind kind, McpTaskRecord seed, String status, long limit, String reason, long nowMillis)
            implements Serializable {

        public static Mutation register(McpTaskRecord seed) {
            return new Mutation(Kind.REGISTER, seed, null, 0, null, seed.createdAtMillis());
        }

        public static Mutation observe(McpTaskRecord seed, String status, long nowMillis) {
            return new Mutation(Kind.OBSERVE, seed, status, 0, null, nowMillis);
        }

        public static Mutation charge(McpTaskRecord seed, long limit, long nowMillis) {
            return new Mutation(Kind.CHARGE, seed, null, limit, null, nowMillis);
        }

        public static Mutation cancel(McpTaskRecord seed, String reason, long nowMillis) {
            return new Mutation(Kind.CANCEL, seed, null, 0, reason, nowMillis);
        }

        /** {@code seed} with the approval to bind in its {@code approvalId}. */
        public static Mutation bindApproval(McpTaskRecord seed, long nowMillis) {
            return new Mutation(Kind.BIND_APPROVAL, seed, null, 0, null, nowMillis);
        }

        public static Mutation revokeApproval(McpTaskRecord seed, String reason, long nowMillis) {
            return new Mutation(Kind.REVOKE_APPROVAL, seed, null, 0, reason, nowMillis);
        }
    }

    /**
     * What a mutation found.
     *
     * @param record         the record after the change; {@code null} when the registry could not answer
     * @param previousStatus the status before it ({@link McpTaskRecord#UNKNOWN} for a record made from the seed)
     * @param changed        {@link Kind#OBSERVE} and {@link Kind#CANCEL}: the status changed
     * @param exceeded       {@link Kind#CHARGE}: the task had made its calls already; nothing was counted
     * @param first          {@link Kind#CANCEL}: this mutation cancelled it; it was not cancelled before.
     *                       {@link Kind#BIND_APPROVAL} and {@link Kind#REVOKE_APPROVAL}: this mutation bound or
     *                       revoked the approval
     */
    record Result(McpTaskRecord record, String previousStatus, boolean changed, boolean exceeded, boolean first)
            implements Serializable {

        /** The registry could not answer. */
        public static Result unavailable() {
            return new Result(null, null, false, false, false);
        }

        public boolean available() {
            return record != null;
        }
    }

    /** Applies {@code mutation} to the record under {@code mutation.seed().key()}. Never throws. */
    Result apply(Mutation mutation);

    /** The record under {@code workspaceId/taskRef}, when the registry has one and can answer in time. */
    Optional<McpTaskRecord> find(String workspaceId, String taskRef);

    /** Where the registry lives, for {@code /actuator/gateway-status}: {@code cluster} or {@code local}. */
    String scope();

    /**
     * The change itself, the same for every registry. {@code current} is the stored record or {@code null}; the
     * result's record is what to store (the same object when nothing changed).
     */
    static Result applyTo(McpTaskRecord current, Mutation m) {
        McpTaskRecord base = current != null ? current : m.seed();
        String previous = current != null ? current.status() : McpTaskRecord.UNKNOWN;
        return switch (m.kind()) {
            case REGISTER -> new Result(base, previous, current == null, false, false);
            case OBSERVE -> {
                if (m.status() == null || m.status().equals(base.status()) && current != null) {
                    yield new Result(base, previous, false, false, false);
                }
                // A record made from a seed holds the seed's status; a status seen for it is a change from unknown.
                yield new Result(base.withStatus(m.status(), m.nowMillis()), previous, true, false, false);
            }
            case CHARGE -> base.calls() >= m.limit()
                    ? new Result(base, previous, false, true, false)
                    : new Result(base.withCalls(base.calls() + 1), previous, false, false, false);
            case CANCEL -> {
                if (base.cancelReason() != null && current != null) {
                    yield new Result(base, previous, false, false, false);
                }
                McpTaskRecord cancelled = base.withCancelReason(m.reason());
                boolean changed = !"cancelled".equals(previous);
                yield new Result(changed ? cancelled.withStatus("cancelled", m.nowMillis()) : cancelled, previous,
                        changed, false, true);
            }
            case BIND_APPROVAL -> {
                if (current == null) {
                    yield new Result(base, previous, false, false, base.approvalId() != null);
                }
                if (base.approvalId() != null || m.seed().approvalId() == null) {
                    yield new Result(base, previous, false, false, false);
                }
                yield new Result(base.withApproval(m.seed().approvalId()), previous, false, false, true);
            }
            case REVOKE_APPROVAL -> {
                if (base.approvalRevoked() != null && current != null) {
                    yield new Result(base, previous, false, false, false);
                }
                yield new Result(base.withApprovalRevoked(m.reason() != null ? m.reason() : "revoked"), previous,
                        false, false, true);
            }
        };
    }
}
