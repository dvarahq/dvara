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
package com.dvarahq.core.ratelimit;

import java.util.Optional;

/**
 * Counts the streams a workspace has open and refuses one more when it is at its limit.
 *
 * <p>The data plane takes a {@link Permit} before it opens a stream and releases it when the stream ends,
 * however it ends. A limiter that counts in one process lets each replica admit the limit; one that shares the
 * count across replicas makes the limit hold for the whole fleet. Register a bean of this type to replace the
 * in-process default.
 */
public interface ConcurrentStreamLimiter {

    /**
     * Takes a slot for one more stream in the workspace.
     *
     * @param workspaceId the workspace the stream belongs to; never null
     * @param limit       the most streams the workspace may have open at once; zero or less means no limit, and
     *                    the stream is still counted
     * @return the permit to release when the stream ends, or empty when the workspace already has
     *         {@code limit} streams open
     */
    Optional<Permit> tryAcquire(String workspaceId, int limit);

    /** The streams this limiter counts as open for the workspace now. */
    int openStreams(String workspaceId);

    /** One open stream. */
    interface Permit {

        /** Gives the slot back. A second call does nothing. */
        void release();
    }
}
