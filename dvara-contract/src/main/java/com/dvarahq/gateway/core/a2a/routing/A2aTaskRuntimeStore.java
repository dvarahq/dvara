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

import com.dvarahq.core.util.TtlLruCache;

import java.time.Duration;
import java.util.Optional;

/**
 * Which agent runtime holds each A2A task, as this gateway learned it: from the answer that created the
 * task, or from the control plane. Keyed by the calling workspace, the agent and the task, so a workspace never reads what
 * another one learned. An entry lives for a while after it is written; a miss asks the control plane again.
 *
 * <p>The embedded cluster provides one every gateway shares; without it, each gateway keeps its own
 * ({@link #inProcess}).
 */
public interface A2aTaskRuntimeStore {

    /** The runtime remembered for the task, if any. Never throws. */
    Optional<String> find(String workspaceId, String agentId, String taskId);

    /** Remembers that {@code runtimeId} holds the task. Never throws. */
    void remember(String workspaceId, String agentId, String taskId, String runtimeId);

    /** Where the store keeps its entries: {@code cluster} or {@code process}. */
    String scope();

    /** The key of one entry. */
    static String key(String workspaceId, String agentId, String taskId) {
        return workspaceId + "\u0000" + agentId + "\u0000" + taskId;
    }

    /** The default lifetime of an entry. */
    Duration DEFAULT_LIFETIME = Duration.ofHours(24);

    /** A store held in this process only, for at most {@code lifetime} after each write. */
    static A2aTaskRuntimeStore inProcess(Duration lifetime) {
        int seconds = (int) Math.max(1, Math.min(Integer.MAX_VALUE,
                (lifetime == null ? DEFAULT_LIFETIME : lifetime).toSeconds()));
        TtlLruCache<String> cache = new TtlLruCache<>(100_000, seconds);
        return new A2aTaskRuntimeStore() {
            @Override
            public Optional<String> find(String workspaceId, String agentId, String taskId) {
                return Optional.ofNullable(cache.get(key(workspaceId, agentId, taskId)));
            }

            @Override
            public void remember(String workspaceId, String agentId, String taskId, String runtimeId) {
                if (runtimeId != null) {
                    cache.put(key(workspaceId, agentId, taskId), runtimeId);
                }
            }

            @Override
            public String scope() {
                return "process";
            }
        };
    }
}
