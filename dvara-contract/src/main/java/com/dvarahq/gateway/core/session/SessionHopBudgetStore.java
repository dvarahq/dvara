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
package com.dvarahq.gateway.core.session;

/**
 * Where a session's A2A hop count is kept for its safety budget, shared by every gateway.
 *
 * <p>A hop takes one place in its session's budget before it goes on ({@link #reserve}), and gives it back when it
 * does not reach its peer after all ({@link #release}): a later control refused it, or it was held for approval and
 * denied. So only forwarded hops count. The count is kept apart from billing: the monthly hop cap still counts
 * governed calls as before.
 *
 * <p>The store is not stateless. On a gateway it lives in the gateways' cluster, so hops spread over pods
 * count together; a pod with no cluster keeps it in its own memory.
 */
public interface SessionHopBudgetStore {

    /** What a reservation found. */
    enum Outcome {
        /** A place was taken; {@code count} is the session's count with this hop. */
        RESERVED,
        /** The session has used its budget; nothing was taken. {@code count} is its count. */
        EXCEEDED,
        /** The count could not be read in time; nothing was taken. */
        UNAVAILABLE,
        /**
         * The gateways' cluster is smaller than the minimum size set for the count
         * ({@code a2a.delegation.hop-budget-min-cluster-size}), so the count was not read; nothing was taken.
         */
        BELOW_QUORUM
    }

    /**
     * Where the count is kept, for the status page.
     *
     * @param kind           {@code local}: this pod's memory only; {@code fleet}: the gateways' cluster, at or above
     *                       its minimum size; {@code split}: the cluster, below its minimum size, so the count is not
     *                       used
     * @param clusterSize    the members this pod sees, itself included; 1 for {@code local}
     * @param minClusterSize {@code a2a.delegation.hop-budget-min-cluster-size}; 0 when off
     */
    record Scope(String kind, int clusterSize, int minClusterSize) {

        public static final String LOCAL = "local";
        public static final String FLEET = "fleet";
        public static final String SPLIT = "split";

        public static Scope local() {
            return new Scope(LOCAL, 1, 0);
        }
    }

    /** Where the count is kept. A store in one pod's memory is {@code local}. */
    default Scope scope() {
        return Scope.local();
    }

    /** True when the count is shared between gateways (it may still be below its minimum size). */
    default boolean shared() {
        return false;
    }

    /** The outcome of one reservation. */
    record Reservation(Outcome outcome, long count) {

        public static Reservation unavailable() {
            return new Reservation(Outcome.UNAVAILABLE, -1);
        }

        /** The cluster is below its minimum size. */
        public static Reservation belowQuorum() {
            return new Reservation(Outcome.BELOW_QUORUM, -1);
        }
    }

    /**
     * Takes one place in the budget under {@code key} if fewer than {@code limit} are taken.
     *
     * @param key   a {@link SessionKey}, with a plane prefix
     * @param limit the budget, at least 1
     */
    Reservation reserve(String key, long limit);

    /** Gives back one place under {@code key}; never below zero. Best effort. */
    void release(String key);
}
