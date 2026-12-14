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

import java.util.Iterator;

/**
 * Governs an A2A {@code message/stream} (SSE) hop: the streaming counterpart to
 * {@link A2aGatewayService}. Runs the same pre-stream governance (auth, registry, policy, PII on the
 * outbound message, loop, session), opens the peer's SSE stream, and returns an iterator of
 * governed {@link A2aStreamEvent}s — each PII-enforced in flight — for the controller to emit.
 *
 * <p>A governance rejection is surfaced by throwing {@code GatewayException} before any event is
 * returned (the caller emits a single error event). The returned iterator is self-finalizing: it
 * writes the stream-end summary audit and the {@code a2a_hops} metering row when it is exhausted.</p>
 *
 * <p>Default (unlicensed): NoOp throwing {@code GatewayException("A2A_NOT_AVAILABLE", ...)}.
 * Licensed override: {@code DefaultA2aStreamingService} in {@code dvara-a2a-gateway}.</p>
 */
public interface A2aStreamingService {

    Iterator<A2aStreamEvent> openStream(A2aRequest request);
}