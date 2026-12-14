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

import java.util.Locale;

/**
 * The A2A task lifecycle, with the v1.0 names ({@code TASK_STATE_*}).
 *
 * <p>From the v1.0 {@code TaskState} enum: {@link #COMPLETED}, {@link #FAILED}, {@link #CANCELED} and
 * {@link #REJECTED} are <b>terminal</b> — a task in one "cannot restart", and a refinement is a new task.
 * {@link #INPUT_REQUIRED} and {@link #AUTH_REQUIRED} are <b>interrupted</b>: the task is alive, waiting on
 * something outside it. {@link #SUBMITTED} and {@link #WORKING} are in progress.
 *
 * <p>{@link #parse} reads both wire spellings, because peers on both are live: v1.0's
 * {@code TASK_STATE_AUTH_REQUIRED} and v0.3's {@code auth-required}. A state it does not recognise is
 * {@link #UNKNOWN}, which is neither terminal nor interrupted, so an unrecognised spelling can never make a
 * live task look final.
 */
public enum A2aTaskState {

    SUBMITTED,
    WORKING,
    INPUT_REQUIRED,
    AUTH_REQUIRED,
    COMPLETED,
    FAILED,
    CANCELED,
    REJECTED,
    /** {@code TASK_STATE_UNSPECIFIED}, v0.3's {@code unknown}, or a spelling this build does not know. */
    UNKNOWN;

    /** Terminal: the task is over and may not change again. */
    public boolean terminal() {
        return this == COMPLETED || this == FAILED || this == CANCELED || this == REJECTED;
    }

    /** Interrupted: the task is alive and waiting on input or on authentication. */
    public boolean interrupted() {
        return this == INPUT_REQUIRED || this == AUTH_REQUIRED;
    }

    /** The v1.0 wire name, e.g. {@code TASK_STATE_AUTH_REQUIRED}. */
    public String wireName() {
        return this == UNKNOWN ? "TASK_STATE_UNSPECIFIED" : "TASK_STATE_" + name();
    }

    /**
     * Whether a task last seen in {@code this} state may next be reported in {@code next}.
     *
     * <p>Out of a terminal state only the same state is allowed — a peer re-reporting a finished task, as
     * {@code tasks/get} does on every read. Anything else out of a terminal state is a post-terminal update.
     * Between the live states the protocol names no order, so none is imposed.
     */
    public boolean mayBeFollowedBy(A2aTaskState next) {
        if (next == null) {
            return true;
        }
        return !terminal() || next == this;
    }

    /** Parse a wire value in either spelling; null for null, {@link #UNKNOWN} for anything unrecognised. */
    public static A2aTaskState parse(String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        if (v.startsWith("TASK_STATE_")) {
            v = v.substring("TASK_STATE_".length());
        }
        if ("CANCELLED".equals(v)) {
            v = "CANCELED";
        }
        if ("UNSPECIFIED".equals(v)) {
            return UNKNOWN;
        }
        try {
            return valueOf(v);
        } catch (IllegalArgumentException e) {
            return UNKNOWN;
        }
    }
}
