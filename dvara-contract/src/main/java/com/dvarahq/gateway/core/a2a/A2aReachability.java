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
package com.dvarahq.gateway.core.a2a;

import java.time.Instant;

/**
 * The last reachability check of an A2A agent. A gateway of the agent's cluster reads the peer's
 * Agent Card for the control plane, from the network traffic leaves by, without the client certificate a hop may present.
 * The control plane stores the result; the gateway never reads it back and the config bundle does not carry it.
 *
 * @param checkedAt   when the check ran
 * @param status      what it found
 * @param detail      one sentence for the agent page: why the card could not be read, or null when it was
 * @param latencyMs   how long the answer took, or null when there was none
 * @param cardChanged the card read differs from the one stored on the agent (a refresh records the new one)
 */
public record A2aReachability(Instant checkedAt, Status status, String detail, Integer latencyMs,
                              boolean cardChanged) {

    /** What a check found. */
    public enum Status {
        /** The peer answered with an Agent Card. */
        REACHABLE,
        /** The peer answered, but not with a usable card: an error status, a redirect, too large, or not JSON. */
        NO_CARD,
        /** No answer: the connection failed, the name did not resolve, or the answer took too long. */
        UNREACHABLE,
        /** The egress check refused the card's address, so nothing was sent. */
        NOT_ALLOWED,
        /** No gateway could read the card (none connected, or none that runs the read): nothing was asked. */
        NOT_CHECKED;

        /** The stored value, or null for a row never checked or a value this build does not know. */
        public static Status fromStored(String value) {
            if (value == null || value.isBlank()) {
                return null;
            }
            try {
                return valueOf(value.trim());
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }
}
