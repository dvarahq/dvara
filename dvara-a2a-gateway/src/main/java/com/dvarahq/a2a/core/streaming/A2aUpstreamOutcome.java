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
package com.dvarahq.a2a.core.streaming;

/**
 * A peer's stream that can say why it ended early.
 *
 * <p>The guard reads it once the stream is drained, to end the caller's stream with an error instead of a clean
 * finish. The peer's stream reaches the guard wrapped (by the task lifecycle and the session-kill guard), so each
 * wrapper passes the question on. Before, the guard looked for the reader itself, found a wrapper, and a peer that
 * broke off mid-stream was recorded as a clean end.</p>
 */
public interface A2aUpstreamOutcome {

    /** The error code the stream ended with, or null for a clean end or one not known yet. */
    String failureCode();

    /** The failure code of a stream, when it can say; null otherwise. */
    static String of(java.util.Iterator<?> stream) {
        return stream instanceof A2aUpstreamOutcome outcome ? outcome.failureCode() : null;
    }
}
