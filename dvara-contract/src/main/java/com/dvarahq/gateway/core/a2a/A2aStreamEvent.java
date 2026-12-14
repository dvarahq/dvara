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

/**
 * One governed Server-Sent Event on an A2A {@code message/stream} hop — the A2A analogue of
 * {@code SseChunk} on the LLM plane. Carries the JSON-RPC payload string DVARA emits to the client
 * for this event, after PII enforcement. {@link #finishReason} marks a terminal event
 * ({@code content_filter} when the stream was blocked mid-flight); {@link #done} marks the last event.
 */
public record A2aStreamEvent(String data, String finishReason, boolean done) {

    /** A normal governed data event. */
    public static A2aStreamEvent of(String data) {
        return new A2aStreamEvent(data, null, false);
    }

    /** The final marker event (no data). */
    public static A2aStreamEvent end() {
        return new A2aStreamEvent(null, "stop", true);
    }

    /** A terminal event that stops the stream because governance blocked it. */
    public static A2aStreamEvent blocked(String data) {
        return new A2aStreamEvent(data, "content_filter", true);
    }
}