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
package com.dvarahq.gateway.core.a2a.routing;

/**
 * Asks the control plane which agent runtime holds an A2A task ({@code GET /internal/agents/tasks/{taskId}/runtime}),
 * from the run record the runtime shipped. A gateway asks only on a miss in its {@link A2aTaskRuntimeStore}, or when
 * the runtime it sent a follow-up to answered that it does not hold the task.
 */
public interface A2aTaskRuntimeLookup {

    /** The control plane's answer. */
    sealed interface Answer permits Held, Unknown, Unavailable {
    }

    /** The runtime that holds the task. */
    record Held(String runtimeId) implements Answer {
    }

    /** The control plane holds no record of the task for this gateway's workspaces. */
    record Unknown() implements Answer {
    }

    /** The control plane could not be asked, or keeps no run records ({@code why} says which). */
    record Unavailable(String why) implements Answer {
    }

    /** Never throws. */
    Answer holderOf(String taskId);

    /** A gateway with no channel to the control plane: every question is unanswered. */
    A2aTaskRuntimeLookup NONE = taskId -> new Unavailable("this gateway has no channel to the control plane");
}
